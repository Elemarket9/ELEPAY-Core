package com.elepay.common;

import java.util.Locale;

/**
 * Whether ELEPAY may collect, hold or move customer funds.
 *
 * <ul>
 *   <li>{@link #NON_CUSTODIAL}: ELEPAY is software only. Restaurants take cash or use their own mobile money
 *       merchant number, card machine or bank account, and ELEPAY records the sale with its reference.
 *       No ELEPAY rail, checkout, wallet, ledger balance or payout is used. This is the launch mode
 *       until ELEPAY holds a Bank of Ghana PSP (Enhanced) licence.</li>
 *   <li>{@link #CUSTODIAL}: ELEPAY's own rails, checkout, ledger, settlement and payouts are available.
 *       Only for a licensed deployment.</li>
 * </ul>
 */
public enum CustodyMode {
    NON_CUSTODIAL,
    CUSTODIAL;

    /**
     * Parses a configured value. A missing value fails closed to {@link #NON_CUSTODIAL}; an unknown value
     * is a configuration error, so the application refuses to start instead of guessing.
     */
    public static CustodyMode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return NON_CUSTODIAL;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        try {
            return CustodyMode.valueOf(normalized);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Unknown payment custody mode '" + raw
                    + "' (expected NON_CUSTODIAL or CUSTODIAL)");
        }
    }

    public boolean isCustodial() {
        return this == CUSTODIAL;
    }
}
