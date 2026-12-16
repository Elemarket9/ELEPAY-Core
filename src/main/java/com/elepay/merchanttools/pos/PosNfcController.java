package com.elepay.merchanttools.pos;

import com.elepay.common.ApiException;
import com.elepay.common.PaymentCustody;
import com.elepay.common.RuntimeMode;
import com.elepay.identity.Actor;
import com.elepay.merchanttools.MerchantToolAccess;
import static com.elepay.merchanttools.MerchantToolAccess.Resource.ORDER;
import static com.elepay.merchanttools.MerchantToolAccess.Resource.TERMINAL;
import java.util.UUID;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/pos")
public class PosNfcController {

    private final MerchantToolAccess access;
    private final PosDukptKeyManagementService dukptService;
    private final PosNfcPaymentService nfcPaymentService;
    private final PosOrderService orderService;
    private final PosTenderPolicy tenderPolicy;
    private final PaymentCustody custody;
    private final Environment environment;

    public PosNfcController(
            MerchantToolAccess access,
            PosDukptKeyManagementService dukptService,
            PosNfcPaymentService nfcPaymentService,
            PosOrderService orderService,
            PosTenderPolicy tenderPolicy,
            PaymentCustody custody,
            Environment environment) {
        this.environment = environment;
        this.custody = custody;
        this.tenderPolicy = tenderPolicy;
        this.access = access;
        this.dukptService = dukptService;
        this.nfcPaymentService = nfcPaymentService;
        this.orderService = orderService;
    }

    public record ProvisionDukptRequest(String bdkId) {}

    @PostMapping("/terminals/{terminalId}/dukpt/provision")
    public PosDukptKeyManagementService.TerminalDukptProfile provisionDukpt(
            @PathVariable UUID terminalId,
            @RequestBody(required = false) ProvisionDukptRequest req) {
        requireLegacySandbox();
        UUID merchantId = access.manage(TERMINAL, terminalId);
        // DUKPT keys exist for ELEPAY to read cards itself (acquiring): licensed (custodial) merchants only.
        custody.requireCustodial(merchantId, "ELEPAY card terminal key provisioning");
        return dukptService.provisionTerminal(terminalId, merchantId, req != null ? req.bdkId() : null);
    }

    @PostMapping("/orders/{orderId}/nfc-tap")
    public PosNfcPaymentService.NfcTapResult nfcTap(
            @PathVariable UUID orderId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody PosNfcPaymentService.NfcTapRequest req) {
        requireLegacySandbox();
        var caller = access.operateAccess(ORDER, orderId);
        access.requireOrderBranch(caller, orderId);
        if (req != null && req.terminalId() != null) {
            access.requireTerminal(caller, req.terminalId());
        }
        orderService.getOrder(orderId).ifPresent(order -> {
            if (order.terminalId() != null) {
                access.requireTerminal(caller, order.terminalId());
            }
        });
        tenderPolicy.requireElepay();
        return nfcPaymentService.processNfcTap(orderId, idempotencyKey, req, Actor.current().subject());
    }
    private void requireLegacySandbox() {
        // The legacy manual message falls back to generic card checkout: it is not a reader integration.
        if (RuntimeMode.isProduction(environment)) {
            throw ApiException.forbidden("direct_card_reader_unavailable",
                    "In-person card reader processing is not enabled. Use online Card Checkout or record an external card payment.");
        }
    }

}
