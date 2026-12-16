package com.elepay.common;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/** Preserve configured ordering in network selectors and validation messages. */
public final class MomoNetworks {
    private static final String DEFAULT = "mtn,telecel,airteltigo";
    public static final String COLLECTION = "${elepay.wallet.momo-networks:${elepay.momo.networks:" + DEFAULT + "}}";
    public static final String PAYOUT = "${elepay.payouts.momo-networks:${elepay.momo.networks:" + DEFAULT + "}}";
    public static final Set<String> DEFAULTS = parse(DEFAULT);

    private MomoNetworks() {}

    public static Set<String> parse(String csv) {
        var names = new LinkedHashSet<String>();
        Arrays.stream(csv.split(",")).map(value -> value.trim().toLowerCase(Locale.ROOT))
                .filter(value -> !value.isEmpty()).forEach(names::add);
        if (names.isEmpty()) throw new IllegalArgumentException("Configure at least one mobile money network");
        return java.util.Collections.unmodifiableSet(names);
    }
}
