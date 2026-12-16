package com.elepay.wallet;

import com.elepay.common.MomoNetworks;
import com.elepay.common.ApiException;
import com.elepay.common.Idempotency;
import com.elepay.common.References;
import com.elepay.common.OpsQueue;
import com.elepay.ledger.Ledger;
import com.elepay.outbox.Outbox;
import com.elepay.rails.RailEvents;
import com.elepay.rails.RailTransactions;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

/**
 * Wallet funding through a payment rail. The wallet is credited only when the
 * rail confirms the charge; a pending or unknown outcome stays pending and is
 * resolved by callback or status query, never by charging again.
 */
@RestController
@RequestMapping("/v1/wallet")
class WalletFunding {
    private Set<String> momoNetworks = MomoNetworks.DEFAULTS;

    @org.springframework.beans.factory.annotation.Value(MomoNetworks.COLLECTION)
    void setMomoNetworks(String csv) {
        momoNetworks = MomoNetworks.parse(csv);
    }

    /** Rail purpose for returning a collected top-up that could not be credited to the wallet. */
    static final String TOPUP_REFUND_PURPOSE = "wallet_topup_refund";

    private final JdbcClient db;
    private final Wallets wallets;
    private final RailTransactions rails;
    private final Idempotency idempotency;
    private final Ledger ledger;
    private final Outbox outbox;
    private final TransactionTemplate tx;
    private final TransferLimits limits;
    private final OpsQueue ops;

    @org.springframework.beans.factory.annotation.Value("${elepay.wallet.topup-own-msisdn-only:true}")
    private boolean ownMsisdnOnly = true;

    private com.elepay.common.SettingValues liveSettings;

    /** Business values are console settings (maker-checker), not environment variables. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlatformSettings(com.elepay.common.PlatformSettings platformSettings) {
        this.liveSettings = platformSettings;
    }

    /** Largest single top-up (Settings → Wallets). */
    private long maxTopupPesewas() {
        return (liveSettings != null ? liveSettings : com.elepay.common.SettingValues.DEFAULTS).getLong(WalletSettings.MAX_TOPUP);
    }



    WalletFunding(JdbcClient db, Wallets wallets, RailTransactions rails, Idempotency idempotency, Ledger ledger,
                  Outbox outbox, PlatformTransactionManager tm, TransferLimits limits,
                  OpsQueue ops) {
        this.db = db;
        this.wallets = wallets;
        this.rails = rails;
        this.idempotency = idempotency;
        this.ledger = ledger;
        this.outbox = outbox;
        this.tx = new TransactionTemplate(tm);
        this.limits = limits;
        this.ops = ops;
    }

    record TopUp(@Positive @Max(WalletSettings.TOPUP_CEILING) long amount, @NotBlank @Pattern(regexp = "momo|card") String method,
                 @Size(max = 40) String phone, @Size(max = 20) String network) {}

    record Operation(UUID id, String reference, String kind, long amount, String status, String counterparty,
                     String redirectUrl, java.time.OffsetDateTime createdAt) {}

    @PostMapping("/topups")
    public Operation topUp(@RequestHeader("Idempotency-Key") String key,
                           @RequestHeader(value = "X-Elepay-Channel", required = false) String channel,
                           @Valid @RequestBody TopUp request) {
        long maxTopupPesewas = maxTopupPesewas();
        if (maxTopupPesewas > 0 && request.amount() > maxTopupPesewas) {
            throw ApiException.badRequest("amount_too_large", "Top-up amount exceeds configured limit");
        }
        UUID customer = wallets.customer(com.elepay.identity.Actor.current());
        String msisdn = null;
        if (request.method().equals("momo")) {
            msisdn = References.msisdn(request.phone());
            if (request.network() == null || !momoNetworks.contains(request.network())) throw ApiException.badRequest("invalid_network", "Choose a network from " + String.join(", ", momoNetworks));
        }
        String phone = msisdn;
        if (ownMsisdnOnly && msisdn != null) {
            String own = db.sql("SELECT phone FROM customer WHERE id = :id").param("id", customer).query(String.class).single();
            if (!msisdn.equals(own)) {
                throw ApiException.badRequest("phone_not_on_file", "Top up only from the wallet's verified phone number");
            }
        }
        String payChannel = "MOBILE_APP".equals(channel) ? "MOBILE_APP" : "WEB";
        Operation created = tx.execute(s -> idempotency.execute("wallet-topup:" + customer, key, request, Operation.class, () -> {
            limits.checkCredit(customer, request.amount());
            UUID id = UUID.randomUUID();
            String reference = References.next("TOP");
            var railTx = rails.create(rails.defaultRail(), "charge", "wallet_topup", id, request.amount(),
                    new RailTransactions.Request(request.method(), phone, request.network(), null, null,
                            "ELEPAY wallet top-up " + reference, null, null, null, null, null, null));
            db.sql("""
                    INSERT INTO wallet_operation (id, reference, customer_id, kind, amount, status, rail_tx, counterparty,
                        channel)
                    VALUES (:id, :ref, :c, 'topup', :amount, 'pending', :tx, :cp, :channel)""")
                    .param("id", id).param("ref", reference).param("c", customer).param("amount", request.amount())
                    .param("tx", railTx.id()).param("cp", request.method() + (phone == null ? "" : " +" + phone))
                    .param("channel", payChannel).update();
            return operation(id);
        }));
        UUID railTx = db.sql("SELECT rail_tx FROM wallet_operation WHERE id = :id").param("id", created.id())
                .query(UUID.class).single();
        rails.submit(railTx);
        return operation(created.id());
    }

    @GetMapping("/operations")
    public List<Operation> operations(@RequestParam(defaultValue = "50") int limit) {
        UUID customer = wallets.customer(com.elepay.identity.Actor.current());
        return db.sql("SELECT id FROM wallet_operation WHERE customer_id = :c ORDER BY created_at DESC LIMIT :l")
                .param("c", customer).param("l", Math.max(1, Math.min(limit, 200))).query(UUID.class).list()
                .stream().map(this::operation).toList();
    }

    /** Receipt lookup by reference; only the owner of the operation can read it. */
    @GetMapping("/receipts/{reference}")
    public Operation receipt(@PathVariable String reference) {
        UUID customer = wallets.customer(com.elepay.identity.Actor.current());
        UUID id = db.sql("SELECT id FROM wallet_operation WHERE reference = :r AND customer_id = :c")
                .param("r", reference).param("c", customer).query(UUID.class).optional()
                .orElseThrow(() -> ApiException.notFound("Receipt not found"));
        return operation(id);
    }

    private Operation operation(UUID id) {
        record Row(UUID id, String reference, String kind, long amount, String status, String counterparty,
                   UUID railTx, java.time.OffsetDateTime createdAt) {}
        Row o = db.sql("""
                SELECT id, reference, kind, amount, status, counterparty, rail_tx, created_at
                FROM wallet_operation WHERE id = :id""")
                .param("id", id).query((rs, i) -> new Row(rs.getObject(1, UUID.class), rs.getString(2),
                        rs.getString(3), rs.getLong(4), rs.getString(5), rs.getString(6), rs.getObject(7, UUID.class),
                        rs.getObject(8, java.time.OffsetDateTime.class))).single();
        // A pending top-up shows where to finish paying (card 3-D Secure page).
        String redirect = o.railTx() == null ? null : rails.find(o.railTx())
                .filter(t -> t.status().equals("pending")).map(RailTransactions.RailTx::redirectUrl).orElse(null);
        return new Operation(o.id(), o.reference(), o.kind(), o.amount(), o.status(), o.counterparty(), redirect,
                o.createdAt());
    }

    /** Keeps wallet history in step with the payout module (withdrawals and transfers out of ELEPAY). */
    @EventListener
    void onPayoutStatus(com.elepay.payout.PayoutEvents.StatusChanged event) {
        if (!event.ownerType().equals("customer")) return;
        String status = switch (event.status()) {
            case "succeeded" -> "completed";
            case "failed", "rejected" -> "failed";
            case "returned" -> "returned";
            default -> null;
        };
        if (status == null) return;
        db.sql("""
                UPDATE wallet_operation SET status = :s, updated_at = now()
                WHERE related_id = :p AND customer_id = :c AND kind IN ('withdrawal', 'transfer_out')""")
                .param("s", status).param("p", event.payoutId()).param("c", event.ownerId()).update();
    }

    @EventListener
    @Transactional
    void onSucceeded(RailEvents.Succeeded event) {
        if (!event.purpose().equals("wallet_topup")) return;
        var op = db.sql("SELECT customer_id, reference FROM wallet_operation WHERE id = :id AND status = 'pending' FOR UPDATE")
                .param("id", event.purposeId()).query((rs, i) -> new Object[]{rs.getObject(1, UUID.class), rs.getString(2)})
                .optional();
        if (op.isEmpty()) return;
        UUID customer = (UUID) op.get()[0];
        String reference = (String) op.get()[1];
        String clearing = ledger.openStripedSystem(Ledger.clearing(event.rail()), "clearing", Ledger.GHS, true, event.purposeId());
        try {
            limits.checkCredit(customer, event.amount());
        } catch (ApiException e) {
            // The payer's money has been collected but cannot be credited (KYC tier cap, or the wallet was
            // closed meanwhile). Send it straight back over the same rail rather than leaving it in suspense.
            var original = rails.find(event.railTxId()).orElse(null);
            if (original != null && rails.canRefund(original)) {
                var held = ledger.post(Ledger.Posting.of("wallet-topup-refund", event.purposeId().toString(),
                        "wallet_topup_refund", List.of(
                                Ledger.Leg.debit(clearing, event.amount()),
                                Ledger.Leg.credit(Ledger.REFUNDS_IN_FLIGHT, event.amount())))
                        .describedAs(reference + " returned: tier limit exceeded"));
                var refund = rails.create(original.rail(), "refund", TOPUP_REFUND_PURPOSE, event.purposeId(),
                        event.amount(), rails.refundRequestFor(original, "ELEPAY top-up returned " + reference));
                db.sql("UPDATE wallet_operation SET status = 'returned', journal_tx = :tx, updated_at = now() WHERE id = :id")
                        .param("tx", held.transactionId()).param("id", event.purposeId()).update();
                ops.raise("topup_returned_tier_limit", "medium", "wallet_operation:" + reference, Map.of(
                        "customerId", customer.toString(), "amount", event.amount(), "rail", event.rail(),
                        "reason", e.getMessage(), "refundRailTx", refund.id().toString()));
                afterCommit(() -> rails.submit(refund.id()));
                return;
            }
            var suspensePosted = ledger.post(Ledger.Posting.of("wallet-topup-suspense", event.purposeId().toString(),
                    "suspense", List.of(
                            Ledger.Leg.debit(clearing, event.amount()),
                            Ledger.Leg.credit(Ledger.SUSPENSE, event.amount())))
                    .describedAs(reference + " tier limit exceeded"));
            db.sql("UPDATE wallet_operation SET status = 'failed', journal_tx = :tx, updated_at = now() WHERE id = :id")
                    .param("tx", suspensePosted.transactionId()).param("id", event.purposeId()).update();
            ops.raise("topup_exceeded_tier_limit", "high", "wallet_operation:" + reference, Map.of(
                    "customerId", customer.toString(),
                    "amount", event.amount(),
                    "rail", event.rail(),
                    "reason", e.getMessage(),
                    "journalTx", suspensePosted.transactionId().toString()));
            return;
        }
        var posted = ledger.post(Ledger.Posting.of("wallet-topup", event.purposeId().toString(), "wallet_topup", List.of(
                Ledger.Leg.debit(clearing, event.amount()),
                Ledger.Leg.credit(CustomerDirectory.available(customer), event.amount()))).describedAs(reference));
        db.sql("UPDATE wallet_operation SET status = 'completed', journal_tx = :tx, updated_at = now() WHERE id = :id")
                .param("tx", posted.transactionId()).param("id", event.purposeId()).update();
        outbox.publish("wallet", reference, "wallet.topup.completed",
                Map.of("reference", reference, "amount", event.amount()), Set.of());
    }

    /** A returned top-up reached the payer: release the funds held for it. */
    @EventListener
    @Transactional
    void onTopupRefundSucceeded(RailEvents.Succeeded event) {
        if (!event.purpose().equals(TOPUP_REFUND_PURPOSE)) return;
        String clearing = ledger.openStripedSystem(Ledger.clearing(event.rail()), "clearing", Ledger.GHS, true, event.purposeId());
        ledger.post(Ledger.Posting.of("wallet-topup-refund-completion", event.railTxId().toString(),
                "wallet_topup_refund_completion", List.of(
                        Ledger.Leg.debit(Ledger.REFUNDS_IN_FLIGHT, event.amount()),
                        Ledger.Leg.credit(clearing, event.amount()))));
    }

    /**
     * The rail delivered a top-up return it had first reported as failed. The money is still held in refunds in
     * flight (nothing retries a top-up return automatically), so the return is completed now, under the same key a
     * timely success would have used, so that operations do not retry it or credit the wallet as well. If refunds in
     * flight no longer covers it (it was settled by hand meanwhile), the rest is recorded against
     * {@link Ledger#LATE_RAIL_SUCCESS_RECEIVABLE} instead of failing the callback.
     */
    @EventListener
    @Transactional
    void onTopupRefundLateSucceeded(RailEvents.LateSucceeded event) {
        if (!event.purpose().equals(TOPUP_REFUND_PURPOSE)) return;
        String clearing = ledger.openStripedSystem(Ledger.clearing(event.rail()), "clearing", Ledger.GHS, true, event.purposeId());
        long covered = Math.min(event.amount(), Math.max(0, ledger.lockBalance(Ledger.REFUNDS_IN_FLIGHT)));
        long shortfall = event.amount() - covered;
        var legs = new java.util.ArrayList<Ledger.Leg>();
        if (covered > 0) legs.add(Ledger.Leg.debit(Ledger.REFUNDS_IN_FLIGHT, covered));
        if (shortfall > 0) {
            ledger.openSystem(Ledger.LATE_RAIL_SUCCESS_RECEIVABLE, "suspense", Ledger.GHS, true);
            legs.add(Ledger.Leg.debit(Ledger.LATE_RAIL_SUCCESS_RECEIVABLE, shortfall));
        }
        legs.add(Ledger.Leg.credit(clearing, event.amount()));
        var posted = ledger.post(Ledger.Posting.of("wallet-topup-refund-completion", event.railTxId().toString(),
                "wallet_topup_refund_completion", legs)
                .describedAs("Top-up return delivered by the rail after it was reported failed"));
        ops.raise("topup_return_paid_late", "high", "wallet_operation:" + event.purposeId(), Map.of(
                "amount", event.amount(), "railTx", event.railTxId().toString(), "shortfall", shortfall,
                "journalTx", posted.transactionId().toString(),
                "note", "The rail delivered this top-up return after reporting it failed. It is now completed from"
                        + " refunds_in_flight: do not retry it or credit the customer's wallet."
                        + (shortfall > 0 ? " refunds_in_flight was short by " + shortfall + ", recorded against "
                        + Ledger.LATE_RAIL_SUCCESS_RECEIVABLE + "; check whether the customer was paid twice." : "")));
    }

    /** The return could not be delivered: the money stays held in refunds in flight for operations to resolve. */
    @EventListener
    void onTopupRefundFailed(RailEvents.Failed event) {
        if (!event.purpose().equals(TOPUP_REFUND_PURPOSE)) return;
        ops.raise("topup_return_failed", "high", "wallet_operation:" + event.purposeId(), Map.of(
                "amount", event.amount(), "reason", String.valueOf(event.reason()), "railTx", event.railTxId().toString(),
                "note", "Funds are held in refunds_in_flight; retry the return or credit the customer once their limit allows"));
    }

    private static void afterCommit(Runnable action) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void afterCommit() {
                            try {
                                action.run();
                            } catch (RuntimeException e) {
                                // Still 'created': scheduled rail recovery submits it.
                                org.slf4j.LoggerFactory.getLogger(WalletFunding.class)
                                        .warn("Top-up return submission deferred to recovery: {}", e.getMessage());
                            }
                        }
                    });
        } else {
            action.run();
        }
    }

    @EventListener
    void onFailed(RailEvents.Failed event) {
        if (!event.purpose().equals("wallet_topup")) return;
        db.sql("UPDATE wallet_operation SET status = 'failed', updated_at = now() WHERE id = :id AND status = 'pending'")
                .param("id", event.purposeId()).update();
    }
}
