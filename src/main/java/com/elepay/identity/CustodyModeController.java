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
 * <p>Custody is on from launch. Any operations administrator can switch it off, for the whole platform or
 * one merchant, at once and with a recorded reason. Switching it back on, platform-wide or for a merchant,
 * is reserved to the main administrator. Every switch needs a fresh security-key sign-in ({@link FreshStrongAuth}).
 */
@RestController
public class CustodyModeController {
    private final PaymentCustody custody;
    private final FreshStrongAuth freshAuth;

    public CustodyModeController(PaymentCustody custody, FreshStrongAuth freshAuth) {
        this.custody = custody;
        this.freshAuth = freshAuth;
    }

    public record DeploymentCustody(CustodyMode deploymentMode, boolean custodial) {}

    public record SetMerchantCustodyRequest(String mode, String reason) {}

    public record SetPlatformCustodyRequest(Boolean enabled, String reason) {}

    @GetMapping("/v1/ops/custody-mode/platform")
    public PaymentCustody.PlatformCustody platform() {
        Actor.current().requireOps();
        return custody.platformCustody();
    }

    @PutMapping("/v1/ops/custody-mode/platform")
    public PaymentCustody.PlatformCustody setPlatform(@RequestBody SetPlatformCustodyRequest request) {
        Actor actor = Actor.current();
        actor.requireUser();
        if (request == null || request.enabled() == null) {
            throw ApiException.badRequest("enabled_required", "enabled must be true or false");
        }
        if (request.enabled()) {
            actor.requireMainAdmin();
        } else {
            actor.requireOpsAdmin();
        }
        freshAuth.require(request.enabled() ? "switch payment custody on" : "switch payment custody off");
        return custody.setPlatformEnabled(request.enabled(), request.reason(), actor.subject());
    }

    @GetMapping("/v1/ops/custody-mode")
    public DeploymentCustody deployment() {
        Actor.current().requireOps();
        return new DeploymentCustody(custody.deploymentMode(), custody.isDeploymentCustodial());
    }

    @GetMapping("/v1/ops/merchants/{merchantId}/custody-mode")
    public PaymentCustody.MerchantCustody merchant(@PathVariable UUID merchantId) {
        Actor.current().require(com.elepay.identity.Duty.VIEW_MERCHANTS);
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
        if (mode.isCustodial()) {
            actor.requireMainAdmin();
        }
        freshAuth.require("change a merchant's payment custody");
        return custody.setMerchantMode(merchantId, mode, request.reason(), actor.subject());
    }
}
