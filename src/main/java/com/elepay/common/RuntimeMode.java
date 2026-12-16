package com.elepay.common;

import java.util.List;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/**
 * The one answer to "is this production?". Simulated networks, development sign-in and the settings that relax
 * money controls exist only on the test classpath, so the packaged application is always production: it refuses to
 * start with a test profile, and no setting can talk it out of a control. When in doubt the answer is production.
 */
public final class RuntimeMode implements ApplicationContextInitializer<ConfigurableApplicationContext> {
    private static final List<String> TEST_PROFILES = List.of("test", "dev", "sandbox");
    /** Present only in src/test/resources, so never inside the packaged application. */
    private static final boolean TEST_CLASSPATH =
            RuntimeMode.class.getClassLoader().getResource("META-INF/elepay-test-classpath") != null;

    public static boolean isProduction(Environment env) {
        return isProduction(env, TEST_CLASSPATH);
    }

    static boolean isProduction(Environment env, boolean testClasspath) {
        if (!testClasspath || env == null) return true;
        String declared = env.getProperty("elepay.environment", "").trim();
        if (declared.equalsIgnoreCase("production") || declared.equalsIgnoreCase("prod")) return true;
        return env.acceptsProfiles(Profiles.of("prod", "production", "pilot"))
                || !env.acceptsProfiles(Profiles.of(TEST_PROFILES.toArray(String[]::new)));
    }

    /** Guards helpers that exist only for the test suite: calling one from the packaged application fails. */
    public static void requireTestClasspath(String helper) {
        requireTestClasspath(helper, TEST_CLASSPATH);
    }

    static void requireTestClasspath(String helper, boolean testClasspath) {
        if (!testClasspath) throw new UnsupportedOperationException(helper + " is available to the test suite only");
    }

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        refuseTestProfiles(List.of(context.getEnvironment().getActiveProfiles()), TEST_CLASSPATH);
    }

    static void refuseTestProfiles(List<String> active, boolean testClasspath) {
        if (testClasspath) return;
        for (String profile : active) {
            if (TEST_PROFILES.stream().anyMatch(profile::equalsIgnoreCase)) {
                throw new IllegalStateException("The packaged application cannot run with the '" + profile
                        + "' profile: simulated networks and development settings are not part of it");
            }
        }
    }
}
