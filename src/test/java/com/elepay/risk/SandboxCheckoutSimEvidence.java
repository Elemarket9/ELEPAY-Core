package com.elepay.risk;

import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** The two documented simulated MoMo checkout fixtures require no real telco. Not packaged in production. */
@Component
@Profile("(sandbox | test) & !prod & !production & !pilot")
class SandboxCheckoutSimEvidence implements CheckoutSimEvidence {
    private final Environment env;
    SandboxCheckoutSimEvidence(Environment env) { this.env = env; }

    @Override
    public boolean hasStableSignal(String phone, String network) {
        String mode = env.getProperty("elepay.environment", "").trim();
        return (mode.isEmpty() || "sandbox".equalsIgnoreCase(mode) || "test".equalsIgnoreCase(mode))
                && "sandbox".equals(env.getProperty("elepay.rails.default"))
                && env.getProperty("elepay.rails.sandbox.enabled", Boolean.class, false)
                && "mtn".equalsIgnoreCase(network)
                && ("233240000000".equals(phone) || "233240000001".equals(phone));
    }
}
