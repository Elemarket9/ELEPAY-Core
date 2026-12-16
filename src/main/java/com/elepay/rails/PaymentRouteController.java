package com.elepay.rails;

import com.elepay.common.ApiException;
import com.elepay.identity.Actor;
import com.elepay.security.DualControl;
import com.elepay.security.MakerCheckerService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.springframework.web.bind.annotation.*;

/**
 * Console view and change requests for payment routes. Any operations user with a view of it can read them; technical operations
 * proposes a change and a different one approves it in the maker-checker queue.
 */
@RestController
@RequestMapping("/v1/ops/payment-routes")
class PaymentRouteController {
    private final PaymentRoutes routes;
    private final PaymentRouteChangeHandler changes;
    private final RailRegistry rails;
    private final NetworkHealthDetector health;
    private final MakerCheckerService makerChecker;
    private final DualControl dualControl;

    PaymentRouteController(PaymentRoutes routes, PaymentRouteChangeHandler changes, RailRegistry rails,
                           NetworkHealthDetector health, MakerCheckerService makerChecker, DualControl dualControl) {
        this.routes = routes;
        this.changes = changes;
        this.rails = rails;
        this.health = health;
        this.makerChecker = makerChecker;
        this.dualControl = dualControl;
    }

    record Connection(String name, boolean healthy) {}

    record PendingRoute(String proposalId, Map<String, Object> change, String proposedBy, String reason,
                        OffsetDateTime proposedAt) {}

    record RoutesView(List<PaymentRoutes.Route> routes, List<PendingRoute> pending, List<Connection> connections,
                      List<String> momoNetworks) {}

    record RouteChangeRequest(@NotBlank String channel, @Size(max = 32) String network,
                              @NotBlank @Size(max = 64) String mainRail, @Size(max = 64) String backupRail,
                              @NotNull Integer costBps, @NotNull Long costFixed, @NotNull Boolean enabled,
                              @NotNull Integer expectedVersion, @NotBlank @Size(max = 500) String reason) {}

    @GetMapping
    RoutesView paymentRoutes() {
        Actor.current().require(com.elepay.identity.Duty.VIEW_TECHNICAL);
        var connections = new TreeSet<>(rails.names()).stream().filter(name -> !"sandbox".equals(name))
                .map(name -> new Connection(name, health.isRailHealthyForRouting(name))).toList();
        return new RoutesView(routes.list(), pending(), connections, List.copyOf(changes.momoNetworks()));
    }

    @GetMapping("/{channel}/{network}/history")
    List<PaymentRoutes.HistoryEntry> paymentRouteHistory(@PathVariable String channel, @PathVariable String network) {
        Actor.current().require(com.elepay.identity.Duty.VIEW_TECHNICAL);
        return routes.history(channel, network);
    }

    /** Validates now, so the checker only ever sees routes that would be accepted. */
    @PostMapping("/changes")
    Map<String, Object> proposeRouteChange(@Valid @RequestBody RouteChangeRequest r) {
        Actor actor = Actor.current();
        actor.require(com.elepay.identity.Duty.CHANGE_ROUTES);
        var change = changes.validate(new PaymentRoutes.Change(r.channel(), r.network(), r.mainRail(), r.backupRail(),
                r.costBps(), r.costFixed(), r.enabled(), r.expectedVersion()));
        String id = PaymentRouteChangeHandler.resourceId(change);
        var current = routes.find(change.channel(), change.network()).orElse(null);
        if ((current == null ? 0 : current.version()) != change.expectedVersion()) {
            throw ApiException.conflict("route_changed", "This route has changed; reload and try again");
        }
        if (current != null && current.enabled() == change.enabled() && current.mainRail().equals(change.mainRail())
                && java.util.Objects.equals(current.backupRail(), change.backupRail())
                && current.costBps() == change.costBps() && current.costFixed() == change.costFixed()) {
            throw ApiException.badRequest("route_unchanged", "That is already the current route");
        }
        if (pending().stream().anyMatch(p -> id.equals(p.change().get("channel") + ":" + p.change().get("network")))) {
            throw ApiException.conflict("route_change_pending",
                    "A change to this route is already awaiting approval; approve or reject it first");
        }
        // Throws 202 pending_approval when dual control is on (always, outside local test runs).
        dualControl.hold(PaymentRouteChangeHandler.ACTION, "payment_route", id, null,
                PaymentRouteChangeHandler.payload(change), r.reason(), actor);
        var applied = routes.apply(change, actor.subject(), actor.subject(), null, r.reason());
        return Map.of("status", "applied", "route", applied);
    }

    private List<PendingRoute> pending() {
        return makerChecker.listProposals("PENDING").stream()
                .filter(p -> PaymentRouteChangeHandler.ACTION.equals(p.actionType()) && p.payload() != null)
                .filter(p -> p.expiresAt() == null || p.expiresAt().isAfter(OffsetDateTime.now()))
                .map(p -> new PendingRoute(p.id().toString(), p.payload(), p.proposedBy(), p.reason(), p.proposedAt()))
                .toList();
    }
}
