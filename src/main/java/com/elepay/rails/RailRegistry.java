package com.elepay.rails;

import com.elepay.common.ApiException;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Registered network adapters only. An absent connection is never treated as an operational rail. */
@Component
public class RailRegistry {
    private final Map<String, PaymentRail> rails;
    private final String defaultName;
    private String temporaryBankRail = "";

    private PaymentRoutes routes;
    private NetworkHealthDetector health;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRouting(PaymentRoutes routes, NetworkHealthDetector health) {
        this.routes = routes;
        this.health = health;
    }

    RailRegistry(List<PaymentRail> adapters, @Value("${elepay.rails.default:}") String configuredDefault) {
        this.rails = adapters.stream().collect(Collectors.toMap(PaymentRail::name, Function.identity()));
        if (!configuredDefault.isBlank() && !rails.containsKey(configuredDefault))
            throw new IllegalStateException("Configured default payment rail is not registered");
        this.defaultName = !configuredDefault.isBlank() ? configuredDefault
                : rails.size() == 1 ? rails.keySet().iterator().next() : "none";
    }

    @org.springframework.beans.factory.annotation.Autowired
    void configureTemporaryBankAccounts(@Value("${elepay.rails.temporary-bank-accounts.enabled:false}") boolean enabled,
            @Value("${elepay.rails.temporary-bank-accounts.rail:}") String name) {
        if (enabled && rails.get(name) instanceof TemporaryBankAccountRail bank
                && bank.supports("charge", "bank", null)) temporaryBankRail = name;
    }

    boolean permitsNewTemporaryBankAccounts(String railName) {
        return !temporaryBankRail.isBlank() && temporaryBankRail.equals(railName);
    }

    public PaymentRail get(String name) {
        PaymentRail rail = rails.get(name);
        if (rail == null) throw ApiException.unprocessable("rail_unavailable", "Payment rail " + name + " is not configured");
        return rail;
    }

    /**
     * The connection for a new payment: the approved route if there is one, otherwise the connection named after the
     * network. Never crosses networks merely because one adapter is installed. Called once, before anything is sent;
     * a payment already sent stays on its connection whatever happens, because sending it twice could pay twice.
     */
    public String select(String direction, String channel, String network) {
        if (TemporaryBankTransfers.isBankCharge(direction, channel)) {
            if (!temporaryBankRail.isBlank()) return temporaryBankRail;
            throw ApiException.unprocessable("temporary_bank_accounts_unavailable",
                    "Bank transfer is not available for this checkout");
        }
        if ("sandbox".equals(defaultName)) return "sandbox"; // Only a test-classpath bean can supply this name.
        if (routes != null && channel != null) {
            var route = routes.active(channel.toLowerCase(java.util.Locale.ROOT), network);
            if (route.isPresent()) return follow(route.get(), direction, channel, network);
        }
        String name = switch (channel == null ? "" : channel.toLowerCase(java.util.Locale.ROOT)) {
            case "momo" -> network == null ? "" : network.toLowerCase(java.util.Locale.ROOT);
            case "bank" -> ("payout".equalsIgnoreCase(direction) && rails.containsKey(CustodianBankPaymentRail.RAIL_NAME))
                    ? CustodianBankPaymentRail.RAIL_NAME
                    : "bank";
            case "card" -> "card";
            case "ghqr" -> "ghqr";
            default -> "";
        };
        if (name.isBlank() || get(name) instanceof TemporaryBankAccountRail || !get(name).supports(direction, channel, network))
            throw ApiException.unprocessable("rail_unavailable", "No supported operational connection for this transaction");
        return name;
    }

    /** Main first. The backup is used when the main is missing, cannot do this operation, or is down while it is not. */
    private String follow(PaymentRoutes.Route route, String direction, String channel, String network) {
        List<String> usable = java.util.stream.Stream.of(route.mainRail(), route.backupRail())
                .filter(name -> name != null && rails.containsKey(name)
                        && !(rails.get(name) instanceof TemporaryBankAccountRail)
                        && rails.get(name).supports(direction, channel, network)).toList();
        if (usable.isEmpty())
            throw ApiException.unprocessable("rail_unavailable", "No supported operational connection for this transaction");
        return usable.stream().filter(name -> health == null || health.isRailHealthyForRouting(name)).findFirst()
                .orElse(usable.getFirst());
    }

    public String defaultName() {
        return defaultName;
    }

    public java.util.Set<String> names() {
        return rails.keySet();
    }
}
