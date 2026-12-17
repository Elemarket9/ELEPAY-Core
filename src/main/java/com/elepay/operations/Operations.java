package com.elepay.operations;

import com.elepay.common.OpsQueue;
import com.elepay.identity.Actor;
import com.elepay.identity.Duty;
import com.elepay.ledger.Ledger;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/** Operations console APIs: exception queue, ledger integrity, overview and audit trail. */
@RestController
@RequestMapping("/v1/ops")
class Operations {
    private final OpsQueue queue;
    private final Ledger ledger;
    private final JdbcClient db;

    Operations(OpsQueue queue, Ledger ledger, JdbcClient db) {
        this.queue = queue;
        this.ledger = ledger;
        this.db = db;
    }

    record Resolution(@NotBlank @Size(max = 1000) String resolution) {}

    @GetMapping("/queue")
    @Transactional(readOnly = true)
    public List<OpsQueue.Item> list(@RequestParam(defaultValue = "open") String status) {
        Actor actor = Actor.current();
        actor.requireOps();
        // Money, fraud and security exceptions go to the departments that handle them.
        boolean backOffice = actor.can(Duty.VIEW_TECHNICAL);
        return queue.list(status).stream().filter(item -> backOffice || !sensitive(item)).toList();
    }

    private static boolean sensitive(OpsQueue.Item item) {
        String kind = item.kind() == null ? "" : item.kind().toLowerCase(java.util.Locale.ROOT);
        return "high".equalsIgnoreCase(item.severity())
                || kind.contains("recon") || kind.contains("rail") || kind.contains("payout")
                || kind.contains("custodian") || kind.contains("security") || kind.contains("fraud")
                || kind.contains("ledger") || kind.contains("audit");
    }

    @PostMapping("/queue/{id}/resolve")
    public Map<String, String> resolve(@PathVariable UUID id, @Valid @RequestBody Resolution request) {
        Actor actor = Actor.current();
        actor.requireOps();
        var item = queue.find(id).orElseThrow(() -> com.elepay.common.ApiException.notFound("Ops item not found"));
        if (sensitive(item) && !actor.canManageFinance() && !actor.canFreezeRisk()) {
            throw com.elepay.common.ApiException.forbidden("Finance or Risk/Compliance role required to resolve this exception");
        }
        queue.resolve(id, actor.subject(), request.resolution());
        return Map.of("status", "resolved");
    }

    /** Every balance must equal the sum of its journal entries and every currency must net to zero. */
    @GetMapping("/ledger/integrity")
    @Transactional(readOnly = true)
    public Ledger.Integrity integrity() {
        Actor.current().require(Duty.VIEW_TECHNICAL);
        return ledger.integrity();
    }

    @GetMapping("/overview")
    @Transactional(readOnly = true)
    public Map<String, Object> overview() {
        Actor actor = Actor.current();
        actor.requireOps();
        Map<String, Object> totals = new java.util.LinkedHashMap<>(db.sql("""
                SELECT (SELECT count(*) FROM ops_item WHERE status = 'open') AS open_items,
                       (SELECT count(*) FROM merchant WHERE status = 'pending_review') AS merchants_pending_review,
                       (SELECT count(*) FROM rail_transaction WHERE status IN ('created', 'pending', 'unknown')) AS rail_open,
                       (SELECT count(*) FROM dispute WHERE status = 'open') AS disputes_open,
                       (SELECT count(*) FROM outbox_event WHERE published_at IS NULL) AS outbox_backlog,
                       (SELECT count(*) FROM webhook_delivery WHERE status = 'dead') AS webhooks_dead,
                       (SELECT coalesce(sum(total_paid), 0) FROM checkout WHERE paid_at > now() - interval '1 day') AS paid_24h,
                       (SELECT count(*) FROM checkout WHERE paid_at > now() - interval '1 day') AS checkouts_24h""")
                .query().singleRow());
        if (!actor.can(Duty.VIEW_BUSINESS)) totals.keySet().removeAll(List.of("paid_24h", "checkouts_24h"));
        return totals;
    }

    @GetMapping("/disputes")
    @Transactional(readOnly = true)
    public List<Map<String, Object>> disputes(@RequestParam(defaultValue = "open") String status) {
        Actor.current().require(Duty.VIEW_MERCHANTS);
        return db.sql("""
                SELECT d.id, c.reference AS checkout, d.line, d.amount, d.reason, d.status, d.created_at, m.trading_name AS merchant
                FROM dispute d JOIN checkout c ON c.id = d.checkout_id
                JOIN checkout_allocation a ON a.checkout_id = d.checkout_id AND a.line = d.line
                JOIN merchant m ON m.id = a.merchant_id WHERE d.status = :s ORDER BY d.created_at DESC LIMIT 200""")
                .param("s", status).query().listOfRows();
    }

    @GetMapping("/audit")
    @Transactional(readOnly = true)
    public List<Map<String, Object>> audit(@RequestParam String subject) {
        Actor actor = Actor.current();
        if (!actor.can(Duty.VIEW_RISK)) {
            throw com.elepay.common.ApiException.forbidden("Risk/Compliance or Operations Administrator role required for audit log");
        }
        if (subject == null || subject.isBlank()) {
            throw com.elepay.common.ApiException.badRequest("blank_subject", "Audit subject must not be blank");
        }
        String trimmedSubject = subject.trim();
        String normalized = trimmedSubject.startsWith("customer:") ? trimmedSubject.substring("customer:".length()) : trimmedSubject;
        return db.sql("""
                SELECT actor, action, subject, details::text AS details, created_at
                FROM audit_log
                WHERE subject = :s OR subject = :norm OR subject = ('customer:' || :norm)
                ORDER BY id DESC LIMIT 200""")
                .param("s", trimmedSubject).param("norm", normalized).query().listOfRows();
    }

    @GetMapping("/reconciliation/runs")
    @Transactional(readOnly = true)
    public List<Map<String, Object>> runs() {
        Actor.current().require(Duty.VIEW_FINANCE);
        return db.sql("SELECT id, rail, period, imported_by, summary::text AS summary, created_at FROM reconciliation_run ORDER BY created_at DESC LIMIT 100")
                .query().listOfRows();
    }

    @GetMapping("/me")
    public Map<String, Object> me() {
        Actor actor = Actor.current();
        actor.requireOps();
        return Map.of(
                "subject", actor.subject(),
                "roles", actor.roles(),
                "primaryRole", actor.primaryRole(),
                "permissions", Map.of(
                        "canApproveMakerChecker", actor.isOpsAdmin(),
                        "canFreezeRisk", actor.canFreezeRisk(),
                        "canManageFinance", actor.canManageFinance(),
                        "canOnboardMerchants", actor.canOnboardMerchants(),
                        "canManageSupport", actor.canManageSupport()
                ),
                "duties", java.util.Arrays.stream(Duty.values()).filter(actor::can).map(Enum::name).toList()
        );
    }

    @GetMapping("/merchants/search")
    @Transactional(readOnly = true)
    public List<Map<String, Object>> searchMerchants(@RequestParam(defaultValue = "") String q) {
        Actor.current().require(Duty.VIEW_MERCHANTS);
        String trimmed = q == null ? "" : q.trim();
        String escaped = trimmed.toLowerCase(java.util.Locale.ROOT)
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        String like = "%" + escaped + "%";
        return db.sql("""
                SELECT m.id, m.merchant_code, m.legal_name, m.trading_name, m.status, m.contact_phone,
                       m.fee_bps, m.settlement_delay_hours, m.created_at,
                       COALESCE(k.payouts_frozen, false) AS frozen, k.reason AS freeze_reason
                FROM merchant m
                LEFT JOIN merchant_kill_switch k ON k.merchant_id = m.id
                WHERE (:empty = true
                       OR lower(m.trading_name) LIKE :like ESCAPE '\\'
                       OR lower(m.legal_name) LIKE :like ESCAPE '\\'
                       OR lower(COALESCE(m.merchant_code, '')) LIKE :like ESCAPE '\\'
                       OR lower(COALESCE(m.contact_phone, '')) LIKE :like ESCAPE '\\'
                       OR m.id::text = :exact)
                ORDER BY m.created_at DESC
                LIMIT 50""")
                .param("empty", trimmed.isEmpty())
                .param("like", like)
                .param("exact", trimmed)
                .query().listOfRows();
    }

    @GetMapping("/merchants/{id}/controls")
    @Transactional(readOnly = true)
    public Map<String, Object> merchantControls(@PathVariable UUID id) {
        Actor actor = Actor.current();
        actor.require(Duty.VIEW_MERCHANTS);
        var merchant = db.sql("""
                SELECT m.id, m.merchant_code, m.legal_name, m.trading_name, m.kind, m.status, m.contact_phone,
                       m.fee_bps, m.settlement_delay_hours, m.created_at,
                       m.reviewed_by, m.reviewed_at, m.review_note,
                       COALESCE(k.payouts_frozen, false) AS frozen, k.reason AS freeze_reason,
                       (SELECT p.trading_name FROM marketplace_seller_directory d
                            JOIN merchant p ON p.id = d.marketplace_id
                            WHERE d.seller_id = m.id AND d.managed
                            ORDER BY d.marketplace_id LIMIT 1) AS managed_by_marketplace
                FROM merchant m
                LEFT JOIN merchant_kill_switch k ON k.merchant_id = m.id
                WHERE m.id = :id""")
                .param("id", id)
                .query().listOfRows();
        if (merchant.isEmpty()) {
            throw com.elepay.common.ApiException.notFound("Merchant not found");
        }
        var apiKeys = db.sql("""
                SELECT id, prefix AS key_prefix, COALESCE(key_type, 'legacy') AS key_type,
                       CASE WHEN revoked_at IS NOT NULL THEN 'revoked'
                            WHEN expires_at IS NOT NULL AND expires_at <= now() THEN 'expired'
                            WHEN expires_at IS NOT NULL THEN 'expiring'
                            ELSE 'active' END AS status,
                       label, created_at, revoked_at, expires_at
                FROM api_credential
                WHERE merchant_id = :id
                ORDER BY created_at DESC
                LIMIT 50""")
                .param("id", id)
                .query().listOfRows();
        var terminals = db.sql("""
                SELECT id, serial_number, model, status, paired_at, created_at
                FROM pos_terminal
                WHERE merchant_id = :id
                ORDER BY created_at DESC
                LIMIT 50""")
                .param("id", id)
                .query().listOfRows();
        var balances = db.sql("""
                SELECT bucket, currency, balance
                FROM ledger_account
                WHERE owner_type = 'merchant' AND owner_id = :id
                ORDER BY currency, bucket""")
                .param("id", id)
                .query().listOfRows();
        // Onboarding screening: open PEP cases and open screening alerts for this merchant (read-only reporting).
        // Who is politically exposed is personal data: only the staff who decide on it see the flags and the note.
        boolean seesScreening = actor.can(Duty.ONBOARD) || actor.can(Duty.VIEW_RISK);
        var screening = !seesScreening ? null : db.sql("""
                SELECT 'pep_case' AS kind, c.status AS status, c.match_confidence::text AS detail, c.created_at
                FROM pep_screening_case c
                WHERE c.customer_id = :id AND c.status IN ('SENIOR_REVIEW_REQUIRED', 'REJECTED')
                UNION ALL
                SELECT o.kind, o.status, o.severity AS detail, o.created_at
                FROM ops_item o
                WHERE o.subject = :subject AND o.status = 'open' AND o.kind IN ('pep_match', 'pep_screening_failed')
                ORDER BY created_at DESC""")
                .param("id", id).param("subject", "merchant:" + id)
                .query().listOfRows();
        var body = new java.util.LinkedHashMap<String, Object>();
        var details = new java.util.LinkedHashMap<>(merchant.get(0));
        if (!seesScreening) details.remove("review_note");
        body.put("merchant", details);
        body.put("balances", actor.can(Duty.VIEW_MERCHANT_MONEY) ? balances : List.of());
        body.put("apiKeys", apiKeys);
        body.put("terminals", terminals);
        if (seesScreening) body.put("screening", screening);
        return body;
    }

    /**
     * Export transactions for an explicitly selected rail.
     * with Transaction ID, Transaction Date/Time, Transaction Amount, Transaction Status,
     * Credit Customer Name, and Debit Customer Name.
     */
    @GetMapping("/compliance/rail-transactions")
    @Transactional(readOnly = true)
    public List<Map<String, Object>> railTransactions(
            @RequestParam String rail,
            @RequestParam(defaultValue = "30") int days,
            @RequestParam(defaultValue = "500") int limit) {
        Actor actor = Actor.current();
        if (!actor.can(Duty.VIEW_RISK) && !actor.can(Duty.VIEW_FINANCE)) {
            throw com.elepay.common.ApiException.forbidden("Risk/Compliance, Finance, or Ops Admin role required");
        }
        int safeDays = Math.max(1, Math.min(days, 365));
        int safeLimit = Math.max(1, Math.min(limit, 5000));
        return db.sql("""
                SELECT rt.reference AS transaction_id,
                       rt.rail_reference AS rail_financial_id,
                       rt.created_at AS transaction_date_time,
                       rt.direction,
                       rt.amount AS amount_pesewas,
                       rt.currency,
                       rt.status AS transaction_status,
                       CASE
                           WHEN rt.direction = 'charge' THEN COALESCE(NULLIF(m.trading_name, ''), 'ELEPAY Collection')
                           ELSE COALESCE(NULLIF(rt.request->>'accountName', ''), rt.msisdn, 'Recipient')
                       END AS credit_customer_name,
                       CASE
                           WHEN rt.direction = 'charge' THEN COALESCE(NULLIF(rt.request->>'customerName', ''), rt.msisdn, 'Payer')
                           ELSE COALESCE(NULLIF(rt.request->>'customerName', ''), 'ELEPAY Disbursement')
                       END AS debit_customer_name,
                       rt.failure_reason
                FROM rail_transaction rt
                LEFT JOIN payment_attempt pa ON rt.purpose = 'checkout' AND pa.id = rt.purpose_id
                LEFT JOIN checkout c ON c.id = pa.checkout_id
                LEFT JOIN merchant m ON m.id = c.collector_id
                WHERE rt.rail = :rail
                  AND rt.created_at >= now() - make_interval(days => :days)
                ORDER BY rt.created_at DESC
                LIMIT :lim""")
                .param("rail", rail)
                .param("days", safeDays)
                .param("lim", safeLimit)
                .query().listOfRows();
    }
}
