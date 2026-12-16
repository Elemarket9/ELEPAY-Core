package com.elepay.merchanttools.pos;

import com.elepay.common.ApiException;
import com.elepay.identity.Actor;
import com.elepay.merchant.MerchantAccess;
import com.elepay.merchanttools.MerchantToolAccess;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Non-custodial launch endpoints: which payments a POS may offer, end-of-day reconciliation against the
 * restaurant's own statements, and the traction report (per merchant and platform-wide for operations).
 */
@RestController
public class PosLaunchController {
    private final MerchantToolAccess access;
    private final PosPaymentOptions paymentOptions;
    private final PosTractionService traction;
    private final PosReconciliationService reconciliations;

    public PosLaunchController(MerchantToolAccess access, PosPaymentOptions paymentOptions,
                               PosTractionService traction, PosReconciliationService reconciliations) {
        this.access = access;
        this.paymentOptions = paymentOptions;
        this.traction = traction;
        this.reconciliations = reconciliations;
    }

    public record ReconciliationRequest(UUID merchantId, UUID branchId,
                                        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate businessDate,
                                        Map<TenderType, Long> declared, Long tolerancePesewas, String notes) {}

    @GetMapping("/v1/pos/payment-options")
    public PosPaymentOptions.PaymentOptions paymentOptions(@RequestParam(required = false) UUID merchantId) {
        return paymentOptions.forMerchant(resolveScope(merchantId, null).merchantId());
    }

    @GetMapping("/v1/pos/reports/traction")
    public PosTractionService.TractionReport merchantTraction(
            @RequestParam(required = false) UUID merchantId,
            @RequestParam(required = false) UUID branchId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        Scope scope = resolveScope(merchantId, branchId);
        return traction.forMerchant(scope.merchantId(), scope.branchId(), from, to);
    }

    @GetMapping("/v1/ops/traction")
    public PosTractionService.TractionReport platformTraction(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        Actor.current().require(com.elepay.identity.Duty.VIEW_BUSINESS);
        return traction.platform(from, to);
    }

    @PostMapping("/v1/pos/reconciliations")
    public PosReconciliationService.EodReconciliation submitReconciliation(@RequestBody ReconciliationRequest req) {
        if (req == null) {
            throw ApiException.badRequest("request_required", "Reconciliation details are required");
        }
        MerchantAccess.Access caller = access.operateAccess(req.merchantId());
        UUID branchId = req.branchId();
        if (caller.branchScoped()) {
            // Branch staff reconcile their own branch only.
            if (branchId != null) {
                access.requireBranch(caller, branchId);
            }
            branchId = caller.branchId();
        } else if (branchId != null) {
            access.branch(req.merchantId(), branchId);
        }
        return reconciliations.submit(new PosReconciliationService.SubmitRequest(req.merchantId(), branchId,
                req.businessDate(), req.declared(), req.tolerancePesewas(), req.notes()), Actor.current().subject());
    }

    @GetMapping("/v1/pos/reconciliations")
    public List<PosReconciliationService.EodReconciliation> listReconciliations(
            @RequestParam(required = false) UUID merchantId,
            @RequestParam(required = false) UUID branchId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        Scope scope = resolveScope(merchantId, branchId);
        return reconciliations.list(scope.merchantId(), scope.branchId(), from, to);
    }

    private record Scope(UUID merchantId, UUID branchId) {}

    /** Same merchant and branch isolation rules as the owner daily report. */
    private Scope resolveScope(UUID requestedMerchantId, UUID requestedBranchId) {
        UUID merchantId = requestedMerchantId;
        if (merchantId == null) {
            Actor actor = Actor.current();
            if (actor.isApiKey()) {
                merchantId = actor.apiKeyMerchant();
            }
        }
        MerchantAccess.Access caller = access.viewAccess(merchantId);
        UUID branchId;
        if (caller.branchScoped()) {
            if (requestedBranchId != null) {
                access.requireBranch(caller, requestedBranchId);
            }
            branchId = caller.branchId();
        } else if (requestedBranchId != null) {
            access.branch(merchantId, requestedBranchId);
            branchId = requestedBranchId;
        } else {
            branchId = null;
        }
        return new Scope(merchantId, branchId);
    }
}
