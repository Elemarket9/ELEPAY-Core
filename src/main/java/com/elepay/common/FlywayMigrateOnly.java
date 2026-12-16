package com.elepay.common;

import java.util.Arrays;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;

/**
 * One-shot migration entry point for production (audit finding 6.1).
 *
 * <p>Started as {@code java -jar elepay.jar --elepay.migrate-only} by the {@code elepay-migrate} compose
 * service. It applies the same migrations, from the same jar, with the same Flyway settings production uses,
 * but connects as {@code elepay_migrator} and exits without starting the Spring context: no web server, no
 * schedulers, no rail clients. The migrator password therefore never reaches the long-running app container,
 * which connects as the unprivileged {@code elepay_app} and runs in {@code elepay.flyway.mode=validate}.
 *
 * <p>Environment: {@code ELEPAY_DB_URL}, {@code ELEPAY_FLYWAY_USER} (default {@code elepay_migrator}),
 * {@code ELEPAY_FLYWAY_PASSWORD}, and optionally {@code ELEPAY_DB_LEAST_PRIVILEGE} (default {@code true}).
 */
public final class FlywayMigrateOnly {
    public static final String ARGUMENT = "--elepay.migrate-only";
    static final String DEFAULT_USER = "elepay_migrator";

    private FlywayMigrateOnly() {}

    public static boolean requested(String[] args) {
        return args != null && Arrays.asList(args).contains(ARGUMENT);
    }

    public static MigrateResult runVerified(Map<String, String> env) {
        PostgresTlsPolicy.requireVerified(required(env, "ELEPAY_DB_URL"), null, "Production migration");
        return run(env);
    }

    public static MigrateResult run(Map<String, String> env) {
        return configure(env).load().migrate();
    }

    /** The production Flyway settings (mirrors application-prod.properties). Visible for tests. */
    static org.flywaydb.core.api.configuration.FluentConfiguration configure(Map<String, String> env) {
        String url = required(env, "ELEPAY_DB_URL");
        String user = env.getOrDefault("ELEPAY_FLYWAY_USER", DEFAULT_USER);
        if (user == null || user.isBlank()) user = DEFAULT_USER;
        String password = required(env, "ELEPAY_FLYWAY_PASSWORD");
        String leastPrivilege = env.getOrDefault("ELEPAY_DB_LEAST_PRIVILEGE", "true");
        return Flyway.configure()
                .dataSource(url, user, password)
                .locations("classpath:db/migration")
                .cleanDisabled(true)
                .outOfOrder(false)
                .validateOnMigrate(true)
                // Read by the afterMigrate.sql callback: hand ownership to elepay_owner and apply elepay_app grants.
                .initSql(Boolean.parseBoolean(leastPrivilege) ? "SET elepay.least_privilege = 'true'" : null);
    }

    private static String required(Map<String, String> env, String name) {
        String value = env.get(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " is required for " + ARGUMENT);
        }
        return value;
    }
}
