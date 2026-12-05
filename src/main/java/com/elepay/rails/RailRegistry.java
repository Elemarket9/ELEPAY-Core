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

    RailRegistry(List<PaymentRail> adapters, @Value("${elepay.rails.default:}") String configuredDefault) {
        this.rails = adapters.stream().collect(Collectors.toMap(PaymentRail::name, Function.identity()));
        if (!configuredDefault.isBlank() && !rails.containsKey(configuredDefault))
            throw new IllegalStateException("Configured default payment rail is not registered");
        this.defaultName = !configuredDefault.isBlank() ? configuredDefault
                : rails.size() == 1 ? rails.keySet().iterator().next() : "none";
    }

    public PaymentRail get(String name) {
        PaymentRail rail = rails.get(name);
        if (rail == null) throw ApiException.unprocessable("rail_unavailable", "Payment rail " + name + " is not configured");
        return rail;
    }

    /** Select by explicit channel/network; never cross networks merely because one adapter is installed. */
    public String select(String direction, String channel, String network) {
        if ("sandbox".equals(defaultName)) return "sandbox"; // Only a test-classpath bean can supply this name.
        String name = switch (channel == null ? "" : channel.toLowerCase(java.util.Locale.ROOT)) {
            case "momo" -> mobileMoneyRail(direction, network);
            case "bank" -> ("payout".equalsIgnoreCase(direction) && rails.containsKey(CustodianBankPaymentRail.RAIL_NAME))
                    ? CustodianBankPaymentRail.RAIL_NAME
                    : "ghipss";
            case "card" -> "card";
            // GhQR is cleared by GhIPSS (interoperability gap Q-1: this channel had no route at all).
            case "ghqr" -> "ghipss";
            default -> "";
        };
        if (name.isBlank() || !get(name).supports(direction, channel, network))
            throw ApiException.unprocessable("rail_unavailable", "No supported operational connection for this transaction");
        return name;
    }

    /**
     * The network's own adapter when it is connected; otherwise GhIPSS mobile money interoperability, the
     * national switch built to reach any network's wallet, if it is enabled for that network (gap M-1).
     * Never another operator's adapter.
     */
    private String mobileMoneyRail(String direction, String network) {
        if (network == null || network.isBlank()) return "";
        String own = network.toLowerCase(java.util.Locale.ROOT);
        PaymentRail direct = rails.get(own);
        if (direct != null && direct.supports(direction, "momo", network)) return own;
        PaymentRail ghipss = rails.get("ghipss");
        if (ghipss != null && ghipss.supports(direction, "momo", network)) return "ghipss";
        return own;
    }

    public String defaultName() {
        return defaultName;
    }

    public java.util.Set<String> names() {
        return rails.keySet();
    }
}
