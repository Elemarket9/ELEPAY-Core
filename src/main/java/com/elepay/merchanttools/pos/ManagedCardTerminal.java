package com.elepay.merchanttools.pos;

import java.util.UUID;

/** Adapter boundary for a provider-managed, card-present reader. No cardholder data crosses it. */
public interface ManagedCardTerminal {
    record Sale(UUID id, UUID merchantId, UUID terminalId, long amount, String currency) {}

    enum Outcome { WAITING, DECLINED, CAPTURED }

    record Evidence(Sale sale, Outcome outcome, String providerReference) {}

    /** Stable, deployment-scoped identifier for the account/adapter; never credentials. */
    String accountKey();

    /** Server-side mapping only. Do not take an external terminal or merchant identifier from the browser. */
    boolean isBound(UUID merchantId, UUID terminalId);

    /**
     * Prompt the bound reader. Repeated calls with the same sale ID MUST be idempotent
     * at the provider, even after timeouts and process restarts.
     */
    void prompt(Sale sale);

    /**
     * Query trusted provider status. Populate evidence from verified provider data, not by copying the request.
     * Report CAPTURED only for a final, successful card-present payment, never for authorization alone.
     */
    Evidence lookup(Sale sale);
}
