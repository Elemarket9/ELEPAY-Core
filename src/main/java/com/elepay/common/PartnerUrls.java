package com.elepay.common;

import java.net.URI;
import java.util.Locale;
import java.util.Set;

/**
 * Checks the partner addresses an operator configures. ELEPAY has no built-in address for any partner: a connection
 * without one does not start, and {@code ProductionSafetyCheck} also requires its host on the operator's own
 * allowlist ({@code elepay.outbound.partner-egress.allowed-hosts}).
 */
public final class PartnerUrls {
    private static final Set<String> TEST_HOST_WORDS = Set.of("sandbox", "test", "testing", "uat", "staging", "stg",
            "dev", "demo", "mock", "preprod", "simulator", "localhost", "momodeveloper");

    private PartnerUrls() {}

    /** The configured value, or a clear refusal naming the setting that is missing. */
    public static String required(String setting, String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalStateException(setting + " must be set to the address the partner gave you");
        }
        return url.trim();
    }

    /** A partner's live API origin: https on the standard port, with nothing after the host. */
    public static URI liveOrigin(String setting, String url) {
        URI origin = origin(setting, url);
        if (isTestHost(url)) {
            throw new IllegalStateException(setting + " points at a partner's test system, not its production API");
        }
        return origin;
    }

    /** A partner's test API origin, for test deployments only. */
    public static URI testOrigin(String setting, String url) {
        URI origin = origin(setting, url);
        if (!isTestHost(url)) {
            throw new IllegalStateException(setting + " must point at the partner's test system while test mode is on");
        }
        return origin;
    }

    private static URI origin(String setting, String url) {
        URI u = uri(required(setting, url));
        if (u == null || !"https".equalsIgnoreCase(u.getScheme()) || u.getHost() == null
                || u.getUserInfo() != null || u.getQuery() != null || u.getFragment() != null
                || (u.getPort() != -1 && u.getPort() != 443)
                || !(u.getPath().isEmpty() || u.getPath().equals("/"))) {
            throw new IllegalStateException(setting + " must be the partner's production https API origin, "
                    + "with no path, port, query or credentials");
        }
        return u;
    }

    public static boolean isTestHost(String url) {
        String host = host(url);
        if (host == null) return false;
        for (String word : host.split("[.-]")) {
            if (TEST_HOST_WORDS.contains(word)) return true;
        }
        return false;
    }

    /** Lower-case host of an address, or null when it has none. */
    public static String host(String url) {
        URI u = url == null ? null : uri(url.trim());
        return u == null || u.getHost() == null ? null : u.getHost().toLowerCase(Locale.ROOT);
    }

    private static URI uri(String value) {
        try {
            return URI.create(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
