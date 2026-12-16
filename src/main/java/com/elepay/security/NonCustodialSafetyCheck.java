package com.elepay.security;

import com.elepay.common.CustodyMode;
import com.elepay.common.DormantModules;
import com.elepay.common.PaymentCustody;
import java.util.ArrayList;
import java.util.List;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Refuses to start a non-custodial deployment that still switches on a product which holds or moves
 * customer funds. Applies in every profile: a POS-only (software) deployment must never expose wallets,
 * USSD wallet services, FX, recurring mandates or the dormant credit/settlement modules by accident.
 *
 * <p>The runtime side of the same rule lives in {@code KillSwitchService}: in a non-custodial deployment
 * checkout, card and mobile money rails, payouts and every custodial module report off and cannot be re-enabled.
 */
@Component
public class NonCustodialSafetyCheck {

    /** Flags that must be explicitly {@code false} in a non-custodial deployment (missing counts as on). */
    static final List<String> MUST_BE_OFF = List.of(
            "elepay.stage1.module.consumer-wallet.enabled",
            "elepay.stage1.module.fx.enabled",
            "elepay.stage1.module.ussd.enabled",
            "elepay.stage1.module.mandates.enabled",
            "elepay.modules.ussd.enabled");

    public NonCustodialSafetyCheck(Environment env) {
        List<String> problems = problems(env);
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Unsafe non-custodial configuration:\n - " + String.join("\n - ", problems));
        }
    }

    static List<String> problems(Environment env) {
        List<String> p = new ArrayList<>();
        CustodyMode mode;
        try {
            mode = CustodyMode.parse(env.getProperty(PaymentCustody.PROPERTY));
        } catch (IllegalStateException e) {
            p.add(e.getMessage());
            return p;
        }
        if (mode.isCustodial()) {
            return p;
        }
        for (String flag : MUST_BE_OFF) {
            String value = env.getProperty(flag);
            if (value == null || !"false".equalsIgnoreCase(value.trim())) {
                p.add(flag + " must be false when " + PaymentCustody.PROPERTY
                        + "=NON_CUSTODIAL (current value: '" + value + "')");
            }
        }
        if (env.getProperty(DormantModules.PROPERTY, Boolean.class, false)) {
            p.add(DormantModules.PROPERTY + " must be false when " + PaymentCustody.PROPERTY
                    + "=NON_CUSTODIAL (credit, lending, settlement and agent modules hold funds)");
        }
        return p;
    }
}
