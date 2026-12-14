package com.elepay.security;

import com.elepay.common.MoneyControlsReport;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Refuses to start production when a money-movement control is missing.
 *
 * <p>Wallet transfers and payouts take the kill switch, risk engine and sanctions screener as optional
 * dependencies so unit tests can build them without the full context, and they skip a control whose bean is
 * absent. In production that would mean money moving unchecked. Each of those beans implements
 * {@link MoneyControlsReport}; this check runs after every singleton exists and fails the boot if a required
 * component is missing or reports a missing control. That covers both an absent control bean and one that exists
 * but was not injected (for example an ambiguous second implementation).
 *
 * <p>It depends only on {@code common}, so the security module takes no dependency on wallet or payout. It uses
 * the same profile expression as {@link ProductionSafetyCheck}: it applies unless the deployment is explicitly
 * test, sandbox or dev.
 */
@Component
@Profile("prod | (!test & !sandbox & !dev)")
public class CriticalControlsCheck implements SmartInitializingSingleton {
    /** Money-moving components that must be present and fully wired in production. */
    static final Set<String> REQUIRED_COMPONENTS = Set.of("Wallets", "Payouts");

    private final ObjectProvider<MoneyControlsReport> reports;

    public CriticalControlsCheck(ObjectProvider<MoneyControlsReport> reports) {
        this.reports = reports;
    }

    @Override
    public void afterSingletonsInstantiated() {
        List<String> problems = problems(reports.orderedStream().toList());
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Money-movement controls missing in production:\n - "
                    + String.join("\n - ", problems));
        }
    }

    static List<String> problems(List<MoneyControlsReport> reports) {
        List<String> p = new ArrayList<>();
        Set<String> seen = new TreeSet<>();
        for (MoneyControlsReport report : reports) {
            String name = report.moneyComponentName();
            seen.add(name);
            for (String control : report.missingMoneyControls()) {
                p.add(name + " was built without " + control + "; it would move money without that check");
            }
        }
        for (String required : new TreeSet<>(REQUIRED_COMPONENTS)) {
            if (!seen.contains(required)) {
                p.add(required + " is not in the application context, so its controls cannot be verified");
            }
        }
        return p;
    }
}
