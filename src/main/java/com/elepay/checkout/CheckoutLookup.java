package com.elepay.checkout;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Read-only checkout facts for other modules (the checkout table stays owned by this module). */
@Service
public class CheckoutLookup {
    private final JdbcClient db;

    CheckoutLookup(JdbcClient db) {
        this.db = db;
    }

    /** The merchant that collects a checkout's funds. */
    public Optional<UUID> collectorOf(UUID checkoutId) {
        if (checkoutId == null) return Optional.empty();
        return db.sql("SELECT collector_id FROM checkout WHERE id = :id").param("id", checkoutId)
                .query(UUID.class).optional();
    }
}
