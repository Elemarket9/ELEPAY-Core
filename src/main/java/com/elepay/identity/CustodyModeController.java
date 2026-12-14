package com.elepay.identity;

import com.elepay.common.ApiException;
import com.elepay.common.CustodyMode;
import com.elepay.common.PaymentCustody;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Back-office view and control of payment custody.
 *
 * <p>The deployment mode comes from configuration and cannot be changed over HTTP. Operations
 * administrators can pin an individual merchant: to NON_CUSTODIAL at any time, or to CUSTODIAL only in a
 * licensed deployment, with a recorded reason (normally the signed ELEPAY merchant agreement).
 */
@RestController
public class CustodyModeController {
    private final PaymentCustody custody;

    public CustodyModeController(PaymentCustody custody) {
        this.custody = custody;
    }

    public record DeploymentCustody(CustodyMode deploymentMode, boolean custodial) {}

    public record SetMerchantCustodyRequest(String mode, String reason) {}

    @GetMapping("/v1/ops/custody-mode")
    public DeploymentCustody deployment() {
        Actor.current().requireOps();
        return new DeploymentCustody(custody.deploymentMode(), custody.isDeploymentCustodial());
    }

    @GetMapping("/v1/ops/merchants/{merchantId}/custody-mode")
    public PaymentCustody.MerchantCustody merchant(@PathVariable UUID merchantId) {
        Actor.current().requireOps();
        return custody.merchantCustody(merchantId);
    }

    @PutMapping("/v1/ops/merchants/{merchantId}/custody-mode")
    public PaymentCustody.MerchantCustody setMerchant(@PathVariable UUID merchantId,
                                                      @RequestBody SetMerchantCustodyRequest request) {
        Actor actor = Actor.current();
        actor.requireOpsAdmin();
        if (request == null || request.mode() == null || request.mode().isBlank()) {
            throw ApiException.badRequest("custody_mode_required", "mode must be NON_CUSTODIAL or CUSTODIAL");
        }
        CustodyMode mode;
        try {
            mode = CustodyMode.parse(request.mode());
        } catch (IllegalStateException e) {
            throw ApiException.badRequest("invalid_custody_mode", "mode must be NON_CUSTODIAL or CUSTODIAL");
        }
        return custody.setMerchantMode(merchantId, mode, request.reason(), actor.subject());
    }
}
