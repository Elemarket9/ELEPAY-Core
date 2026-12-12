package com.elepay.security;

import com.elepay.common.SanctionsScreener;
import com.elepay.identity.KillSwitchService;
import com.elepay.payout.Payouts;
import com.elepay.risk.RiskEngineService;
import com.elepay.wallet.Wallets;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Refuses to start production when a money-movement control is missing.
 *
 * <p>{@link Wallets} and {@link Payouts} take the kill switch, risk engine and sanctions screener as optional
 * dependencies so unit tests can build them without the full context. At runtime they skip a control whose bean
 * is absent, so in production a missing or mis-wired bean would mean transfers and payouts run unchecked. This
 * check runs after every singleton exists and fails the boot instead, with the same profile expression as
 * {@link ProductionSafetyCheck}: it applies unless the deployment is explicitly test, sandbox or dev.
 *
 * <p>It checks both that each control bean exists and that the money-moving beans actually received it, which
 * also catches a bean that exists but was not injected (for example an ambiguous second implementation).
 */
@Component
@Profile("prod | (!test & !sandbox & !dev)")
public class CriticalControlsCheck implements SmartInitializingSingleton {
    private final ObjectProvider<KillSwitchService> killSwitch;
    private final ObjectProvider<RiskEngineService> riskEngine;
    private final ObjectProvider<SanctionsScreener> sanctions;
    private final ObjectProvider<Wallets> wallets;
    private final ObjectProvider<Payouts> payouts;

    public CriticalControlsCheck(ObjectProvider<KillSwitchService> killSwitch,
                                 ObjectProvider<RiskEngineService> riskEngine,
                                 ObjectProvider<SanctionsScreener> sanctions,
                                 ObjectProvider<Wallets> wallets,
                                 ObjectProvider<Payouts> payouts) {
        this.killSwitch = killSwitch;
        this.riskEngine = riskEngine;
        this.sanctions = sanctions;
        this.wallets = wallets;
        this.payouts = payouts;
    }

    @Override
    public void afterSingletonsInstantiated() {
        List<String> problems = problems(
                present(killSwitch), present(riskEngine), present(sanctions),
                wallets.getIfAvailable(), payouts.getIfAvailable());
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Money-movement controls missing in production:\n - "
                    + String.join("\n - ", problems));
        }
    }

    /**
     * True only for exactly one bean. Several candidates count as missing: the optional injection points in
     * Wallets and Payouts cannot choose between them.
     */
    private static boolean present(ObjectProvider<?> provider) {
        try {
            return provider.getIfUnique() != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    static List<String> problems(boolean killSwitchPresent, boolean riskEnginePresent, boolean sanctionsPresent,
                                 Wallets wallets, Payouts payouts) {
        List<String> p = new ArrayList<>();
        if (!killSwitchPresent) {
            p.add("No unique KillSwitchService bean: payouts and wallet transfers could not be frozen");
        }
        if (!riskEnginePresent) {
            p.add("No unique RiskEngineService bean: transfers and payouts would skip risk assessment");
        }
        if (!sanctionsPresent) {
            p.add("No unique SanctionsScreener bean: payout beneficiaries would not be screened");
        }
        if (wallets != null) {
            for (String control : wallets.missingCriticalControls()) {
                p.add("Wallets was built without " + control);
            }
        }
        if (payouts != null) {
            for (String control : payouts.missingCriticalControls()) {
                p.add("Payouts was built without " + control);
            }
        }
        return p;
    }
}
