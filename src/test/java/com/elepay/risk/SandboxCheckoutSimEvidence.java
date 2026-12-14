package com.elepay.risk;

import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** The two documented simulated MoMo checkout fixtures require no real telco. Not packaged in production. */
@Component
@Profile("(sandbox | test) & !prod & !production & !pilot")
class SandboxCheckoutSimEvidence implements CheckoutSimEvidence {
    // Explicit local rail fixtures used by settlement, POS, and recovery integration tests.
    // This class belongs to the test artifact, not the main application.
    private static final Set<String> TEST_NUMBERS = Set.of(
            "233240000000", "233240000001", "233241234562", "233241234564",
            "233245550002", "233245550003", "233245550005", "233241112233", "233241000001");
    private final Environment env;
    SandboxCheckoutSimEvidence(Environment env) { this.env = env; }

    @Override
    public boolean hasStableSignal(String phone, String network) {
        String mode = env.getProperty("elepay.environment", "").trim();
        return (mode.isEmpty() || "sandbox".equalsIgnoreCase(mode) || "test".equalsIgnoreCase(mode))
                && "sandbox".equals(env.getProperty("elepay.rails.default"))
                && env.getProperty("elepay.rails.sandbox.enabled", Boolean.class, false)
                && "mtn".equalsIgnoreCase(network)
                && TEST_NUMBERS.contains(phone);
    }
}
