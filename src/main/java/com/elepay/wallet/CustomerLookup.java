package com.elepay.wallet;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.common.References;
import com.elepay.identity.Actor;
import com.elepay.identity.Duty;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/**
 * Finds the customer who is on the line, by their full phone number or wallet ID. There is deliberately no search by
 * name or part of a number, so staff cannot browse customers, and every lookup is written to the audit log.
 */
@RestController
class CustomerLookup {
    record FoundCustomer(UUID id, String name, String phone, String status, int kycTier) {}

    private final JdbcClient db;
    private final Audit audit;

    CustomerLookup(JdbcClient db, Audit audit) {
        this.db = db;
        this.audit = audit;
    }

    @GetMapping("/v1/ops/customers/find")
    @Transactional
    public List<FoundCustomer> findCustomer(@RequestParam String q) {
        Actor actor = Actor.current();
        actor.require(Duty.SUPPORT, Duty.ONBOARD, Duty.RISK);
        String term = q.trim();
        boolean isId = term.matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
        String phone = isId ? "" : phone(term);
        var found = db.sql("""
                SELECT id, display_name, phone, status, kyc_tier FROM customer
                WHERE (:isId AND id = CAST(:id AS uuid)) OR (NOT :isId AND phone = :phone)""")
                .param("isId", isId).param("id", isId ? term : null, java.sql.Types.VARCHAR).param("phone", phone)
                .query((rs, i) -> new FoundCustomer(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getInt(5))).list();
        for (var c : found) audit.record(actor.subject(), "customer.looked_up", "customer:" + c.id(), Map.of());
        return found;
    }

    private static String phone(String term) {
        try {
            return References.msisdn(term);
        } catch (RuntimeException notAPhone) {
            throw ApiException.badRequest("invalid_search", "Enter the customer's full phone number or wallet ID");
        }
    }
}
