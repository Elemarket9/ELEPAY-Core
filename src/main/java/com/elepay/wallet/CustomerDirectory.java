package com.elepay.wallet;

import com.elepay.common.ApiException;
import com.elepay.identity.Actor;
import com.elepay.ledger.Ledger;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Read access to customer wallets for other modules. Never exposes profile data. */
@Service
@org.springframework.core.annotation.Order(1)
public class CustomerDirectory implements com.elepay.common.VerifiedPhone {
    private final JdbcClient db;

    public CustomerDirectory(JdbcClient db) {
        this.db = db;
    }

    /** The signed-in caller's active customer id. */
    public UUID currentCustomer() {
        Actor actor = Actor.current();
        actor.requireUser();
        return db.sql("SELECT id FROM customer WHERE subject = :s AND status = 'active'").param("s", actor.subject())
                .query(UUID.class).optional()
                .orElseThrow(() -> ApiException.notFound("Active customer wallet not found"));
    }

    public Optional<UUID> activeCustomerByPhone(String msisdn) {
        return db.sql("SELECT id FROM customer WHERE phone = :p AND status = 'active'").param("p", msisdn)
                .query(UUID.class).optional();
    }

    public boolean isActive(UUID customer) {
        return db.sql("SELECT count(*) FROM customer WHERE id = :id AND status = 'active'").param("id", customer)
                .query(Long.class).single() > 0;
    }

    /** The customer a wallet operation (top-up, withdrawal) belongs to. */
    public Optional<UUID> customerOfOperation(UUID operationId) {
        if (operationId == null) return Optional.empty();
        return db.sql("SELECT customer_id FROM wallet_operation WHERE id = :id").param("id", operationId)
                .query(UUID.class).optional();
    }

    /** Money leaving a wallet is confirmed on the wallet's own number, which support can move to a new SIM. */
    @Override
    public Optional<String> verifiedPhone(String subject, boolean walletPayment) {
        if (!walletPayment) return Optional.empty();
        return db.sql("SELECT phone FROM customer WHERE subject = :s AND status = 'active'").param("s", subject)
                .query(String.class).optional();
    }

    public Optional<String> phoneOf(UUID customer) {
        return db.sql("SELECT phone FROM customer WHERE id = :id").param("id", customer)
                .query(String.class).optional();
    }

    /**
     * Adds a line to a customer's wallet history. Other modules record wallet payments, refunds and
     * remittances through this method; the wallet module owns the table.
     */
    @org.springframework.transaction.annotation.Transactional(
            propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void recordOperation(String reference, UUID customer, String kind, long amount, String status,
                                String counterparty, UUID journalTx, UUID relatedId) {
        db.sql("""
                INSERT INTO wallet_operation (id, reference, customer_id, kind, amount, status, counterparty, journal_tx, related_id)
                VALUES (:id, :ref, :cust, :kind, :amount, :status, :cp, :tx, :related)""")
                .param("id", UUID.randomUUID()).param("ref", reference).param("cust", customer).param("kind", kind)
                .param("amount", amount).param("status", status).param("cp", counterparty).param("tx", journalTx)
                .param("related", relatedId).update();
    }

    public void redactPii(UUID customerId) {
        String anonymizedPhone = "233" + String.format("%09d", Math.floorMod(customerId.hashCode(), 1_000_000_000L));
        db.sql("""
                UPDATE customer
                SET display_name = 'REDACTED',
                    email = NULL,
                    phone = :phone,
                    status = 'closed'
                WHERE id = :id""")
                .param("phone", anonymizedPhone)
                .param("id", customerId)
                .update();
    }

    public static String available(UUID customer) {
        return Ledger.code("customer", customer, "available", Ledger.GHS);
    }

    public static String reserved(UUID customer) {
        return Ledger.code("customer", customer, "reserved", Ledger.GHS);
    }
}
