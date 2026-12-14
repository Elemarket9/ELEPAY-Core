package com.elepay.common;

import java.util.List;

/**
 * Implemented by beans that move money and take their safety controls (kill switch, risk engine, sanctions
 * screener) as optional dependencies. Production boot reads these reports and refuses to start if any control
 * is missing. Lives in {@code common} so the boot check does not depend on the money-moving modules.
 */
public interface MoneyControlsReport {
    /** Stable name of the money-moving component, for example {@code "Wallets"}. */
    String moneyComponentName();

    /** Names of the controls this bean was built without; empty when fully wired. */
    List<String> missingMoneyControls();
}
