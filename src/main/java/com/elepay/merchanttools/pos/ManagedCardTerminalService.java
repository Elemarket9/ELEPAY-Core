package com.elepay.merchanttools.pos;

import com.elepay.common.ApiException;
import com.elepay.common.RuntimeMode;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ManagedCardTerminalService {
    private record Attempt(ManagedCardTerminal.Sale sale, String accountKey, String state, String reference) {}
    public record Result(UUID id, String state, long amount, String currency, String reference) {}

    private final JdbcClient db;
    private final PosOrderService orders;
    private final PosTenderPolicy policy;
    private final ObjectProvider<ManagedCardTerminal> adapters;
    private final Environment environment;
    private final TransactionTemplate tx;

    ManagedCardTerminalService(JdbcClient db, PosOrderService orders, PosTenderPolicy policy,
                               ObjectProvider<ManagedCardTerminal> adapters, Environment environment,
                               PlatformTransactionManager transactionManager) {
        this.db = db;
        this.orders = orders;
        this.policy = policy;
        this.adapters = adapters;
        this.environment = environment;
        this.tx = new TransactionTemplate(transactionManager);
    }

    private Optional<ManagedCardTerminal> adapter(UUID merchant, UUID terminal) {
        // This isolated slice is deliberately not enabled in production. A reviewed acquiring integration
        // and payment-reservation rules across all tenders are required before removing this safeguard.
        if (RuntimeMode.isProduction(environment) || terminal == null) return Optional.empty();
        return adapters.orderedStream().filter(a -> a.isBound(merchant, terminal))
                .reduce((a, b) -> { throw new IllegalStateException("Multiple card terminal adapters are bound"); });
    }

    public boolean available(UUID merchant, UUID terminal) {
        return policy.allowed(TenderType.EXTERNAL_CARD) && adapter(merchant, terminal).isPresent();
    }

    private ManagedCardTerminal requireAdapter(UUID merchant, UUID terminal) {
        return adapter(merchant, terminal).orElseThrow(() ->
                ApiException.conflict("card_terminal_unavailable", "No managed card reader is configured for this till"));
    }

    private Optional<Attempt> find(UUID orderId, UUID startKey) {
        return db.sql("""
                SELECT id, merchant_id, terminal_id, account_key, amount, currency, state, provider_reference
                FROM pos_managed_card_sale
                WHERE order_id = :order AND (CAST(:key AS uuid) IS NULL OR start_key = :key)
                ORDER BY created_at DESC, id DESC LIMIT 1
                """).param("order", orderId).param("key", startKey, java.sql.Types.OTHER).query((rs, n) ->
                new Attempt(new ManagedCardTerminal.Sale(rs.getObject("id", UUID.class),
                        rs.getObject("merchant_id", UUID.class), rs.getObject("terminal_id", UUID.class),
                        rs.getLong("amount"), rs.getString("currency")), rs.getString("account_key"),
                        rs.getString("state"), rs.getString("provider_reference"))).optional();
    }

    private Optional<Attempt> latest(UUID orderId) { return find(orderId, null); }

    private PosOrderService.PosOrder lockOrder(UUID orderId) {
        db.sql("SELECT id FROM pos_order WHERE id = :id FOR UPDATE")
                .param("id", orderId).query(UUID.class).optional()
                .orElseThrow(() -> ApiException.notFound("Order not found"));
        return orders.getOrder(orderId).orElseThrow(() -> ApiException.notFound("Order not found"));
    }

    public Result start(UUID orderId, UUID merchant, UUID terminal, UUID key) {
        policy.require(TenderType.EXTERNAL_CARD);
        var provider = requireAdapter(merchant, terminal);
        var attempt = Objects.requireNonNull(tx.execute(status -> {
            var order = lockOrder(orderId);
            if (!merchant.equals(order.merchantId()) || !terminal.equals(order.terminalId())) {
                throw ApiException.conflict("order_terminal_changed", "Order is not assigned to this till");
            }
            var existing = find(orderId, key).orElse(null);
            if (existing != null) return existing;
            var prior = latest(orderId).orElse(null);
            if (prior != null && !"DECLINED".equals(prior.state())) {
                throw ApiException.conflict("card_terminal_already_started", "Check the existing reader payment first");
            }
            long amount = Math.subtractExact(order.totalPesewas(), order.paidPesewas());
            if (!"PENDING".equals(order.status()) || amount <= 0) {
                throw ApiException.conflict("order_not_payable", "Order is no longer payable");
            }
            boolean hasOtherTender = db.sql("""
                    SELECT EXISTS (SELECT 1 FROM pos_order_split WHERE order_id = :id)
                        OR EXISTS (SELECT 1 FROM pos_checkout_link WHERE order_id = :id AND status = 'open')
                    """).param("id", orderId).query(Boolean.class).single();
            if (hasOtherTender) throw ApiException.conflict("card_terminal_order_busy",
                    "Resolve the split bill or existing checkout before using the card reader");
            var sale = new ManagedCardTerminal.Sale(UUID.randomUUID(), merchant, terminal, amount, "GHS");
            db.sql("""
                    INSERT INTO pos_managed_card_sale(id, order_id, start_key, merchant_id, terminal_id, account_key, amount, currency, state)
                    VALUES (:id, :order, :key, :merchant, :terminal, :account, :amount, :currency, 'WAITING')
                    """).param("id", sale.id()).param("order", orderId).param("key", key).param("merchant", merchant)
                    .param("terminal", terminal).param("account", provider.accountKey()).param("amount", amount)
                    .param("currency", sale.currency()).update();
            return new Attempt(sale, provider.accountKey(), "WAITING", null);
        }));
        if (!"WAITING".equals(attempt.state())) return result(attempt);
        requireSameAccount(attempt, provider, terminal);
        // Persist first; an ambiguous result leaves the attempt WAITING, not failed. A repeated prompt
        // must reuse this ID. Only it may be queried or resumed until the provider gives final evidence.
        provider.prompt(attempt.sale());
        return result(attempt);
    }

    public Optional<Result> current(UUID orderId) {
        return latest(orderId).map(ManagedCardTerminalService::result);
    }

    public Result refresh(UUID orderId, UUID merchant, UUID terminal) {
        var snapshot = latest(orderId).orElseThrow(() -> ApiException.notFound("No reader payment for this order"));
        if (!merchant.equals(snapshot.sale().merchantId())) throw ApiException.notFound("No reader payment for this order");
        if (!"WAITING".equals(snapshot.state())) return result(snapshot);
        var provider = requireAdapter(merchant, terminal);
        requireSameAccount(snapshot, provider, terminal);
        var evidence = provider.lookup(snapshot.sale());
        if (evidence == null || evidence.outcome() == ManagedCardTerminal.Outcome.WAITING) return result(snapshot);
        if (!snapshot.sale().equals(evidence.sale()) || evidence.outcome() == null) {
            throw ApiException.conflict("card_terminal_evidence_mismatch", "Reader outcome could not be matched to this bill");
        }
        String reference = evidence.providerReference();
        if (evidence.outcome() == ManagedCardTerminal.Outcome.CAPTURED
                && (reference == null || !reference.matches("[A-Za-z0-9:_-]{4,128}"))) {
            throw ApiException.conflict("card_terminal_reference_missing", "Reader did not return a usable payment reference");
        }
        try {
            return settle(orderId, snapshot, evidence, reference, true);
        } catch (ApiException refused) {
            if (evidence.outcome() != ManagedCardTerminal.Outcome.CAPTURED) throw refused;
            // The card was charged but the bill cannot take the tender now (split, or another checkout is open).
            // Keep the provider reference for reconciliation instead of leaving the attempt WAITING for good.
            return settle(orderId, snapshot, evidence, reference, false);
        }
    }

    private Result settle(UUID orderId, Attempt snapshot, ManagedCardTerminal.Evidence evidence, String reference,
                          boolean recordTender) {
        return Objects.requireNonNull(tx.execute(status -> {
            var order = lockOrder(orderId);
            var attempt = latest(orderId).orElseThrow();
            if (!attempt.sale().id().equals(snapshot.sale().id()) || !"WAITING".equals(attempt.state())) return result(attempt);
            String next = "DECLINED";
            if (evidence.outcome() == ManagedCardTerminal.Outcome.CAPTURED) {
                if (!recordTender || !"PENDING".equals(order.status()) || order.paidPesewas() != order.totalPesewas() - attempt.sale().amount()) {
                    next = "REVIEW";
                } else {
                    orders.addTenderPayment(orderId, TenderType.EXTERNAL_CARD, attempt.sale().amount(), reference);
                    next = "RECORDED";
                }
            }
            String storedReference = "DECLINED".equals(next) ? null : reference;
            db.sql("""
                    UPDATE pos_managed_card_sale SET state = :state, provider_reference = :reference, updated_at = now()
                    WHERE id = :id
                    """).param("state", next).param("reference", storedReference, java.sql.Types.VARCHAR)
                    .param("id", attempt.sale().id()).update();
            return result(new Attempt(attempt.sale(), attempt.accountKey(), next, storedReference));
        }));
    }

    private static void requireSameAccount(Attempt attempt, ManagedCardTerminal adapter, UUID terminal) {
        if (!attempt.accountKey().equals(adapter.accountKey()) || !attempt.sale().terminalId().equals(terminal)) {
            throw ApiException.conflict("card_terminal_changed", "Use the original terminal and provider account to reconcile");
        }
    }

    private static Result result(Attempt attempt) {
        return new Result(attempt.sale().id(), attempt.state(), attempt.sale().amount(), attempt.sale().currency(),
                attempt.reference());
    }
}
