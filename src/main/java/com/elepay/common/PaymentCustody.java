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
 * <p>The deployment mode ({@value #PROPERTY}) is the ceiling: a {@link CustodyMode#NON_CUSTODIAL}
 * deployment is non-custodial for every merchant, whatever is stored. In a {@link CustodyMode#CUSTODIAL}
 * (licensed) deployment each merchant is custodial unless an operator has pinned it to non-custodial, so
 * restaurants can be moved onto ELEPAY rails one at a time, each under its own merchant agreement.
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
    private final CustodyMode deploymentMode;

    @Autowired
    public PaymentCustody(JdbcClient db, Audit audit, @Value("${" + PROPERTY + ":}") String configuredMode) {
        this.db = db;
        this.audit = audit;
        this.deploymentMode = CustodyMode.parse(configuredMode);
    }

    /** A fixed deployment mode with no per-merchant overrides (unit tests and wiring outside Spring). */
    public static PaymentCustody fixed(CustodyMode mode) {
        return new PaymentCustody(null, null, mode.name());
    }

    public record MerchantCustody(UUID merchantId, CustodyMode deploymentMode, CustodyMode storedMode,
                                  CustodyMode effectiveMode, String reason, String updatedBy,
                                  OffsetDateTime updatedAt) {}

    public CustodyMode deploymentMode() {
        return deploymentMode;
    }

    public boolean isDeploymentCustodial() {
        return deploymentMode.isCustodial();
    }

    /** The mode that applies to this merchant right now. */
    public CustodyMode modeFor(UUID merchantId) {
        if (!deploymentMode.isCustodial() || merchantId == null || db == null) {
            return deploymentMode;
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
                    + "as cash or through the restaurant's own MoMo number, card machine or bank account.");
        }
    }

    public MerchantCustody merchantCustody(UUID merchantId) {
        if (merchantId == null) {
            throw ApiException.badRequest("merchant_required", "Merchant is required");
        }
        if (db == null) {
            return new MerchantCustody(merchantId, deploymentMode, null, deploymentMode, null, null, null);
        }
        return db.sql("""
                        SELECT mode, reason, updated_by, updated_at
                        FROM merchant_custody_mode WHERE merchant_id = :m""")
                .param("m", merchantId)
                .query((rs, i) -> {
                    CustodyMode stored = CustodyMode.parse(rs.getString("mode"));
                    CustodyMode effective = deploymentMode.isCustodial() ? stored : CustodyMode.NON_CUSTODIAL;
                    return new MerchantCustody(merchantId, deploymentMode, stored, effective,
                            rs.getString("reason"), rs.getString("updated_by"),
                            rs.getObject("updated_at", OffsetDateTime.class));
                })
                .optional()
                .orElseGet(() -> new MerchantCustody(merchantId, deploymentMode, null,
                        deploymentMode, null, null, null));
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
        if (mode.isCustodial() && !deploymentMode.isCustodial()) {
            throw ApiException.conflict("deployment_non_custodial",
                    "This deployment is non-custodial; a merchant cannot be moved onto ELEPAY rails until the "
                            + "deployment runs with " + PROPERTY + "=CUSTODIAL");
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
            details.put("deploymentMode", deploymentMode.name());
            details.put("reason", trimmedReason);
            audit.record(actor != null ? actor : "system", "payments.custody_mode_changed",
                    "merchant:" + merchantId, details);
        }
        return merchantCustody(merchantId);
    }
}
