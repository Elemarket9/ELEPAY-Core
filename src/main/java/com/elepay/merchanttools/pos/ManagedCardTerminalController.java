package com.elepay.merchanttools.pos;

import static com.elepay.merchanttools.MerchantToolAccess.Resource.ORDER;
import static com.elepay.merchanttools.MerchantToolAccess.Resource.TERMINAL;

import com.elepay.common.ApiException;
import com.elepay.merchanttools.MerchantToolAccess;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/pos")
public class ManagedCardTerminalController {
    private final MerchantToolAccess access;
    private final PosOrderService orders;
    private final PosTerminalService terminals;
    private final ManagedCardTerminalService cards;

    ManagedCardTerminalController(MerchantToolAccess access, PosOrderService orders,
                                  PosTerminalService terminals, ManagedCardTerminalService cards) {
        this.access = access;
        this.orders = orders;
        this.terminals = terminals;
        this.cards = cards;
    }

    public record Availability(boolean available) {}

    @GetMapping("/terminals/{terminalId}/managed-card")
    public ResponseEntity<Availability> available(@PathVariable UUID terminalId) {
        var caller = access.operateAccess(TERMINAL, terminalId);
        access.requireTerminal(caller, terminalId);
        var terminal = terminals.getTerminal(terminalId).orElseThrow(() -> ApiException.notFound("Terminal not found"));
        return noStore(new Availability("ACTIVE".equals(terminal.status()) && cards.available(terminal.merchantId(), terminalId)));
    }

    @GetMapping("/orders/{id}/managed-card")
    public ResponseEntity<ManagedCardTerminalService.Result> current(@PathVariable UUID id) {
        scope(id, false);
        return cards.current(id).map(ManagedCardTerminalController::noStore)
                .orElseGet(() -> ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build());
    }

    @PostMapping("/orders/{id}/managed-card")
    public ResponseEntity<ManagedCardTerminalService.Result> start(@PathVariable UUID id,
            @RequestHeader("Idempotency-Key") UUID key) {
        var order = scope(id, true);
        return noStore(cards.start(id, order.merchantId(), order.terminalId(), key));
    }

    @PostMapping("/orders/{id}/managed-card/verify")
    public ResponseEntity<ManagedCardTerminalService.Result> verify(@PathVariable UUID id) {
        var order = scope(id, false);
        return noStore(cards.refresh(id, order.merchantId(), order.terminalId()));
    }

    private PosOrderService.PosOrder scope(UUID id, boolean active) {
        var caller = access.operateAccess(ORDER, id);
        access.requireOrderBranch(caller, id);
        var order = orders.getOrder(id).orElseThrow(() -> ApiException.notFound("Order not found"));
        if (order.terminalId() == null) throw ApiException.conflict("card_terminal_required", "Pair a reader at this till");
        access.requireTerminal(caller, order.terminalId());
        if (active) {
            var terminal = terminals.getTerminal(order.terminalId()).orElseThrow(() -> ApiException.notFound("Terminal not found"));
            if (!"ACTIVE".equals(terminal.status())) throw ApiException.conflict("terminal_not_active", "This till is not active");
        }
        return order;
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
