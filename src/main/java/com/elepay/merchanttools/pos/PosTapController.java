package com.elepay.merchanttools.pos;

import static com.elepay.merchanttools.MerchantToolAccess.Resource.ORDER;
import static com.elepay.merchanttools.MerchantToolAccess.Resource.TERMINAL;

import com.elepay.common.ApiException;
import com.elepay.identity.Actor;
import com.elepay.merchanttools.MerchantToolAccess;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Tap to pay by phone: managers set up a till's tag, cashiers show a bill, customers tap. */
@RestController
public class PosTapController {
    private final MerchantToolAccess access;
    private final PosTapService taps;
    private final PosOrderService orders;
    private final PosTerminalService terminals;
    private final PosTenderPolicy tenderPolicy;

    public PosTapController(MerchantToolAccess access, PosTapService taps, PosOrderService orders,
                            PosTerminalService terminals, PosTenderPolicy tenderPolicy) {
        this.access = access;
        this.taps = taps;
        this.orders = orders;
        this.terminals = terminals;
        this.tenderPolicy = tenderPolicy;
    }

    @GetMapping("/v1/pos/terminals/{terminalId}/tap-point")
    public PosTapService.TapPoint tapPoint(@PathVariable UUID terminalId) {
        var caller = access.viewAccess(TERMINAL, terminalId);
        requireTill(caller, terminalId);
        return taps.tapPoint(terminalId);
    }

    /** {@code signed} asks for an NTAG 424 DNA tag that signs every tap. Leave it out for a plain tag. */
    public record IssueTagRequest(Boolean signed) {}

    /**
     * Issues the address to write on the till's NFC tag and switches off the till's previous tag. For a signed tag
     * the answer includes the signing key, which is never shown again.
     */
    @PostMapping("/v1/pos/terminals/{terminalId}/tap-point")
    public ResponseEntity<PosTapService.TapPoint> issueTapPoint(@PathVariable UUID terminalId,
                                                @RequestBody(required = false) IssueTagRequest req) {
        access.manage(TERMINAL, terminalId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(taps.issue(terminalId, req != null && Boolean.TRUE.equals(req.signed()), Actor.current().subject()));
    }

    @DeleteMapping("/v1/pos/terminals/{terminalId}/tap-point")
    public PosTapService.TapPoint revokeTapPoint(@PathVariable UUID terminalId) {
        access.manage(TERMINAL, terminalId);
        return taps.revoke(terminalId, Actor.current().subject());
    }

    public record StartTapRequest(UUID terminalId, String splitKey) {}

    /** Shows this order's bill to the next phone that taps the till. Safe to repeat: it reuses the same checkout. */
    @PostMapping("/v1/pos/orders/{orderId}/tap")
    public PosTapService.TapSession startTap(@PathVariable UUID orderId, @RequestBody StartTapRequest req) {
        if (req == null || req.terminalId() == null) {
            throw ApiException.badRequest("terminal_required", "Choose the till the customer will tap");
        }
        var order = requireOrder(access.operateAccess(ORDER, orderId), orderId);
        access.belongs(order.merchantId(), TERMINAL, req.terminalId());
        requireTill(access.operateAccess(order.merchantId()), req.terminalId());
        tenderPolicy.requireElepay();
        return taps.start(orderId, req.terminalId(), req.splitKey(), Actor.current().subject());
    }

    @GetMapping("/v1/pos/orders/{orderId}/tap")
    public PosTapService.TapStatus tapStatus(@PathVariable UUID orderId) {
        requireOrder(access.viewAccess(ORDER, orderId), orderId);
        return taps.status(orderId);
    }

    /** Called by the customer's phone after it opens the tag's address. POST, so link previews do not count as taps. */
    @PostMapping("/v1/public/tap/{token}")
    public ResponseEntity<PosTapService.TapResult> tap(@PathVariable String token,
                                       @RequestBody(required = false) PosTapService.TapProof proof) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(taps.tap(token, proof));
    }

    private PosOrderService.PosOrder requireOrder(com.elepay.merchant.MerchantAccess.Access caller, UUID orderId) {
        var order = orders.getOrder(orderId).orElseThrow(() -> ApiException.notFound("Order not found"));
        access.requireBranch(caller, order.branchId());
        if (order.terminalId() != null) access.requireTerminal(caller, order.terminalId());
        return order;
    }

    private void requireTill(com.elepay.merchant.MerchantAccess.Access caller, UUID terminalId) {
        access.requireTerminal(caller, terminalId);
        access.requireBranch(caller, terminals.getTerminal(terminalId)
                .orElseThrow(() -> ApiException.notFound("Terminal not found")).branchId());
    }
}
