package com.elepay.common;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/** Preserve configured ordering in network selectors and validation messages. */
public final class MomoNetworks {

    public static final String COLLECTION = "${elepay.wallet.momo-networks:${elepay.momo.networks:}}";
    public static final String PAYOUT = "${elepay.payouts.momo-networks:${elepay.momo.networks:}}";
    public static final Set<String> DEFAULTS = Set.of();

    private MomoNetworks() {}

    public static Set<String> parse(String csv) {
        var names = new LinkedHashSet<String>();
        Arrays.stream(csv.split(",")).map(value -> value.trim().toLowerCase(Locale.ROOT))
                .filter(value -> !value.isEmpty()).forEach(names::add);
        for (String name : names) {
            if (!name.matches("[a-z0-9][a-z0-9_-]{0,31}"))
                throw new IllegalArgumentException("Invalid mobile money network code");
        }
        return java.util.Collections.unmodifiableSet(names);
    }
}
