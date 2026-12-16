package com.elepay.common;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Single source of truth for whether ELEPAY may touch customer funds, for the deployment and per merchant.
 *
 * <p>Custody is on from launch and controlled in the ops console: any ops admin can switch it off for the
 * whole platform or pin one merchant to non-custodial; only the main admin can switch either back on.
 * {@value #PROPERTY} needs no setting; it remains only as an optional hard ceiling, so a deployment such as
 * POS SaaS can be fixed to {@link CustodyMode#NON_CUSTODIAL}. A merchant with no pin follows the platform.
 *
 * <p>Every code path that would create an ELEPAY checkout, submit to an ELEPAY rail, authorise a card on
 * ELEPAY's behalf or credit a merchant ledger balance calls {@link #requireCustodial(UUID, String)} first.
 */
@Component
public class PaymentCustody {
    public static final String PROPERTY = "elepay.payments.custody-mode";
    public static final String ERROR_CODE = "custodial_mode_required";

    private final JdbcClient db;
    private final Audit audit;
    /** Optional hard ceiling from configuration; CUSTODIAL unless a deployment (e.g. POS SaaS) pins it off. */
    private final CustodyMode ceiling;
    private static final long SWITCH_CACHE_MILLIS = 5_000;
    private volatile boolean cachedSwitch = true;
    private volatile long cachedAt = 0;

    @Autowired
    public PaymentCustody(JdbcClient db, Audit audit, @Value("${" + PROPERTY + ":}") String configuredMode) {
        this.db = db;
        this.audit = audit;
        this.ceiling = CustodyMode.parse(configuredMode);
    }

    /** A fixed deployment mode with no per-merchant overrides (unit tests and wiring outside Spring). */
    public static PaymentCustody fixed(CustodyMode mode) {
        return new PaymentCustody(null, null, mode.name());
    }

    /** The console switch and what it means right now. */
    public record PlatformCustody(boolean allowedByDeployment, boolean enabled, CustodyMode effectiveMode,
                                  String reason, String updatedBy, OffsetDateTime updatedAt) {}

    public record MerchantCustody(UUID merchantId, CustodyMode deploymentMode, CustodyMode storedMode,
                                  CustodyMode effectiveMode, String reason, String updatedBy,
                                  OffsetDateTime updatedAt) {}

    /** The platform-wide mode right now: the configured ceiling, then the ops console switch. */
    public CustodyMode deploymentMode() {
        return ceiling.isCustodial() && switchOn() ? CustodyMode.CUSTODIAL : CustodyMode.NON_CUSTODIAL;
    }

    public boolean isDeploymentCustodial() {
        return deploymentMode().isCustodial();
    }

    public boolean allowedByDeployment() {
        return ceiling.isCustodial();
    }

    private boolean switchOn() {
        if (db == null) return true;
        long now = System.currentTimeMillis();
        if (now - cachedAt < SWITCH_CACHE_MILLIS) return cachedSwitch;
        // A missing row or an unreadable switch fails closed: custody is treated as off.
        boolean on;
        try {
            on = db.sql("SELECT enabled FROM platform_custody_switch WHERE id = 1")
                    .query(Boolean.class).optional().orElse(false);
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(PaymentCustody.class)
                    .error("Could not read the payment custody switch; treating custody as off: {}", e.getMessage());
            return false;
        }
        cachedSwitch = on;
        cachedAt = now;
        return on;
    }

    public PlatformCustody platformCustody() {
        if (db == null) {
            return new PlatformCustody(ceiling.isCustodial(), true, deploymentMode(), null, null, null);
        }
        cachedAt = 0;
        return db.sql("SELECT enabled, reason, updated_by, updated_at FROM platform_custody_switch WHERE id = 1")
                .query((rs, i) -> new PlatformCustody(ceiling.isCustodial(), rs.getBoolean("enabled"),
                        ceiling.isCustodial() && rs.getBoolean("enabled") ? CustodyMode.CUSTODIAL : CustodyMode.NON_CUSTODIAL,
                        rs.getString("reason"), rs.getString("updated_by"),
                        rs.getObject("updated_at", OffsetDateTime.class)))
                .optional()
                .orElseGet(() -> new PlatformCustody(ceiling.isCustodial(), false, CustodyMode.NON_CUSTODIAL,
                        null, null, null));
    }

    /**
     * Switches custody on or off for the whole platform. Who may do which is decided by the caller
     * (any ops admin may switch off; only the main admin may switch on).
     */
    @Transactional
    public PlatformCustody setPlatformEnabled(boolean enabled, String reason, String actor) {
        if (reason == null || reason.isBlank()) {
            throw ApiException.badRequest("reason_required", "A reason is required to switch payment custody");
        }
        String trimmed = reason.trim();
        if (trimmed.length() > 500) {
            throw ApiException.badRequest("reason_too_long", "Reason must be 500 characters or fewer");
        }
        if (enabled && !ceiling.isCustodial()) {
            throw ApiException.conflict("deployment_non_custodial",
                    "This deployment is configured as non-custodial (" + PROPERTY + "), so custody cannot be switched on");
        }
        if (db == null) throw new IllegalStateException("The custody switch needs a database");
        db.sql("""
                INSERT INTO platform_custody_switch (id, enabled, reason, updated_by, updated_at)
                VALUES (1, :enabled, :reason, :by, now())
                ON CONFLICT (id) DO UPDATE SET enabled = :enabled, reason = :reason, updated_by = :by, updated_at = now()""")
                .param("enabled", enabled).param("reason", trimmed).param("by", actor != null ? actor : "system")
                .update();
        cachedAt = 0;
        if (audit != null) {
            audit.record(actor != null ? actor : "system",
                    enabled ? "payments.custody_switched_on" : "payments.custody_switched_off",
                    "platform:custody", Map.of("reason", trimmed));
        }
        return platformCustody();
    }

    /** The mode that applies to this merchant right now. */
    public CustodyMode modeFor(UUID merchantId) {
        CustodyMode platform = deploymentMode();
        if (!platform.isCustodial() || merchantId == null || db == null) {
            return platform;
        }
        return db.sql("SELECT mode FROM merchant_custody_mode WHERE merchant_id = :m")
                .param("m", merchantId)
                .query(String.class)
                .optional()
                .map(CustodyMode::parse)
                .orElse(CustodyMode.CUSTODIAL);
    }

    public boolean isCustodial(UUID merchantId) {
        return modeFor(merchantId).isCustodial();
    }

    /**
     * Refuses a custodial operation for a non-custodial merchant or deployment.
     *
     * @param capability what was attempted, in words a cashier or developer understands
     */
    public void requireCustodial(UUID merchantId, String capability) {
        if (!isCustodial(merchantId)) {
            throw ApiException.unprocessable(ERROR_CODE, capability + " is not available: ELEPAY runs in "
                    + "non-custodial mode for this merchant and does not collect or hold funds. Record the payment "
                    + "as cash or through the restaurant's own mobile money number, card machine or bank account.");
        }
    }

    public MerchantCustody merchantCustody(UUID merchantId) {
        if (merchantId == null) {
            throw ApiException.badRequest("merchant_required", "Merchant is required");
        }
        CustodyMode platform = deploymentMode();
        if (db == null) {
            return new MerchantCustody(merchantId, platform, null, platform, null, null, null);
        }
        return db.sql("""
                        SELECT mode, reason, updated_by, updated_at
                        FROM merchant_custody_mode WHERE merchant_id = :m""")
                .param("m", merchantId)
                .query((rs, i) -> {
                    CustodyMode stored = CustodyMode.parse(rs.getString("mode"));
                    CustodyMode effective = platform.isCustodial() ? stored : CustodyMode.NON_CUSTODIAL;
                    return new MerchantCustody(merchantId, platform, stored, effective,
                            rs.getString("reason"), rs.getString("updated_by"),
                            rs.getObject("updated_at", OffsetDateTime.class));
                })
                .optional()
                .orElseGet(() -> new MerchantCustody(merchantId, platform, null,
                        platform, null, null, null));
    }

    /**
     * Pins a merchant to a mode. Moving a merchant to {@link CustodyMode#CUSTODIAL} is only possible in a
     * licensed (custodial) deployment and needs a recorded reason, such as the signed merchant agreement.
     */
    @Transactional
    public MerchantCustody setMerchantMode(UUID merchantId, CustodyMode mode, String reason, String actor) {
        if (merchantId == null || mode == null) {
            throw ApiException.badRequest("custody_mode_required", "Merchant and custody mode are required");
        }
        if (reason == null || reason.isBlank()) {
            throw ApiException.badRequest("reason_required", "A reason is required to change a merchant's custody mode");
        }
        if (mode.isCustodial() && !ceiling.isCustodial()) {
            throw ApiException.conflict("deployment_non_custodial",
                    "This deployment is configured as non-custodial (" + PROPERTY + "), so a merchant cannot be "
                            + "moved onto ELEPAY rails");
        }
        if (db == null) {
            throw new IllegalStateException("Merchant custody overrides need a database");
        }
        String trimmedReason = reason.trim();
        if (trimmedReason.length() > 500) {
            throw ApiException.badRequest("reason_too_long", "Reason must be 500 characters or fewer");
        }
        try {
            db.sql("""
                    INSERT INTO merchant_custody_mode (merchant_id, mode, reason, updated_by, updated_at)
                    VALUES (:m, :mode, :reason, :by, now())
                    ON CONFLICT (merchant_id) DO UPDATE SET
                        mode = :mode, reason = :reason, updated_by = :by, updated_at = now()""")
                    .param("m", merchantId)
                    .param("mode", mode.name())
                    .param("reason", trimmedReason)
                    .param("by", actor != null ? actor : "system")
                    .update();
        } catch (DataIntegrityViolationException e) {
            throw ApiException.notFound("merchant_not_found", "Merchant not found");
        }
        if (audit != null) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("mode", mode.name());
            details.put("deploymentMode", deploymentMode().name());
            details.put("reason", trimmedReason);
            audit.record(actor != null ? actor : "system", "payments.custody_mode_changed",
                    "merchant:" + merchantId, details);
        }
        return merchantCustody(merchantId);
    }
}
