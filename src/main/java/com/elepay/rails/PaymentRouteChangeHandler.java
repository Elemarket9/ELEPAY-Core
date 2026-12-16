package com.elepay.rails;

import com.elepay.common.ApiException;
import com.elepay.common.MomoNetworks;
import com.elepay.security.ApprovedActionHandler;
import com.elepay.security.MakerCheckerService;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Applies an approved {@code PAYMENT_ROUTE_CHANGE}. The same checks run when it is proposed and when it is approved. */
@Component
class PaymentRouteChangeHandler implements ApprovedActionHandler {
    static final String ACTION = "PAYMENT_ROUTE_CHANGE";

    private final PaymentRoutes routes;
    private final RailRegistry rails;
    private final Set<String> momoNetworks;

    PaymentRouteChangeHandler(PaymentRoutes routes, RailRegistry rails,
                              @Value(MomoNetworks.COLLECTION) String collectionNetworks,
                              @Value(MomoNetworks.PAYOUT) String payoutNetworks) {
        this.routes = routes;
        this.rails = rails;
        this.momoNetworks = new LinkedHashSet<>(MomoNetworks.parse(collectionNetworks));
        this.momoNetworks.addAll(MomoNetworks.parse(payoutNetworks));
    }

    Set<String> momoNetworks() {
        return momoNetworks;
    }

    static String resourceId(PaymentRoutes.Change c) {
        return c.channel() + ":" + c.network();
    }

    static Map<String, Object> payload(PaymentRoutes.Change c) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("channel", c.channel());
        p.put("network", c.network());
        p.put("mainRail", c.mainRail());
        p.put("backupRail", c.backupRail());
        p.put("costBps", c.costBps());
        p.put("costFixed", c.costFixed());
        p.put("enabled", c.enabled());
        p.put("expectedVersion", c.expectedVersion());
        return p;
    }

    /** Returns the change with names normalised, or refuses it with a reason the maker can act on. */
    PaymentRoutes.Change validate(PaymentRoutes.Change raw) {
        String channel = clean(raw.channel());
        if (channel == null || !PaymentRoutes.CHANNELS.contains(channel)) {
            throw invalid("Choose mobile money, card, bank or GhQR");
        }
        String network = PaymentRoutes.networkKey(channel, raw.network());
        String main = clean(raw.mainRail());
        String backup = clean(raw.backupRail());
        if (main == null) throw invalid("Choose the main connection");
        if (main.equals(backup)) throw invalid("The backup must be a different connection");
        if (raw.costBps() < 0 || raw.costBps() > 10_000) throw invalid("The percentage cost must be between 0% and 100%");
        if (raw.costFixed() < 0 || raw.costFixed() > 1_000_000) throw invalid("The fixed cost is out of range");
        if (raw.expectedVersion() < 0) throw invalid("The route version is missing");
        if (raw.enabled()) {
            if ("momo".equals(channel) && !momoNetworks.contains(network)) {
                throw invalid("That mobile money network is not switched on for this deployment");
            }
            requireConnection(main, channel, network);
            if (backup != null) requireConnection(backup, channel, network);
        } else if (routes.find(channel, network).isEmpty()) {
            throw invalid("There is no route to switch off"); // A route is switched off even if its connection is gone.
        }
        return new PaymentRoutes.Change(channel, network, main, backup, raw.costBps(), raw.costFixed(), raw.enabled(),
                raw.expectedVersion());
    }

    private void requireConnection(String rail, String channel, String network) {
        if ("sandbox".equals(rail) || !rails.names().contains(rail)) {
            throw invalid("Connection " + rail + " is not installed");
        }
        // Null asks about the channel as a whole: a bank or card route is not tied to one institution.
        String asked = "momo".equals(channel) ? network : null;
        PaymentRail connection = rails.get(rail);
        if (!connection.supports("charge", channel, asked) && !connection.supports("payout", channel, asked)) {
            throw invalid("Connection " + rail + " cannot carry this kind of payment");
        }
    }

    @Override
    public boolean supports(String actionType) {
        return ACTION.equals(actionType);
    }

    @Override
    public void execute(MakerCheckerService.Proposal proposal) {
        Map<String, Object> p = proposal.payload();
        if (p == null || !(p.get("enabled") instanceof Boolean enabled)) {
            throw ApiException.badRequest("invalid_proposal_payload", ACTION + " needs the full route");
        }
        var change = validate(new PaymentRoutes.Change(text(p, "channel"), text(p, "network"), text(p, "mainRail"),
                text(p, "backupRail"), (int) number(p, "costBps"), number(p, "costFixed"), enabled,
                (int) number(p, "expectedVersion")));
        // The resource id is what the queue shows the checker; it must name the same route as the payload.
        if (!resourceId(change).equals(proposal.resourceId())) {
            throw ApiException.badRequest("invalid_proposal_payload", "Proposal resource does not match its route");
        }
        routes.apply(change, proposal.reviewedBy(), proposal.proposedBy(), proposal.id(), proposal.reason());
    }

    private static String text(Map<String, Object> p, String key) {
        return p.get(key) == null ? null : String.valueOf(p.get(key));
    }

    private static long number(Map<String, Object> p, String key) {
        try {
            return Integer.parseInt(String.valueOf(p.get(key)));
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("invalid_proposal_payload", key + " must be a whole number");
        }
    }

    private static String clean(String value) {
        return value == null || value.isBlank() ? null : value.trim().toLowerCase(Locale.ROOT);
    }

    private static ApiException invalid(String message) {
        return ApiException.badRequest("invalid_route", message);
    }
}
