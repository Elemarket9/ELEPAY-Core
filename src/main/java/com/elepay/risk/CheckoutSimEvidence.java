package com.elepay.risk;

/** Trusted, server-side evidence only. Absent evidence is not a stable signal. */
interface CheckoutSimEvidence {
    boolean hasStableSignal(String phone, String network);
}
