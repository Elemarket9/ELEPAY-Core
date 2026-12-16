package com.elepay.common;

import java.util.Locale;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Chooses what the application's own Flyway run does at boot (audit finding 6.1).
 *
 * <ul>
 *   <li>{@code migrate} (default for local, sandbox and test): apply pending migrations, as before.</li>
 *   <li>{@code validate} (production): the runtime role {@code elepay_app} cannot run DDL, so migrations are
 *       applied beforehand by {@link FlywayMigrateOnly} as {@code elepay_migrator}. The app only checks that
 *       every migration it ships has been applied with a matching checksum, and refuses to start otherwise.</li>
 * </ul>
 * The {@code flywayInitializer} bean still exists in both modes, so beans that depend on it keep working.
 */
@Configuration(proxyBeanMethods = false)
public class ElepayFlywayStrategy {

    public enum Mode { MIGRATE, VALIDATE }

    @Bean
    FlywayMigrationStrategy elepayFlywayMigrationStrategy(@Value("${elepay.flyway.mode:migrate}") String mode,
                                                          org.springframework.core.env.Environment environment) {
        FlywayMigrationStrategy delegate = strategy(parse(mode));
        return flyway -> {
            String url = environment.getProperty("spring.flyway.url", "");
            if (RuntimeMode.isProduction(environment) && !url.isBlank()) {
                PostgresTlsPolicy.requireVerified(url, null, "Production Flyway");
            }
            delegate.migrate(flyway);
        };
    }

    static Mode parse(String raw) {
        String value = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (value.isEmpty()) return Mode.MIGRATE;
        try {
            return Mode.valueOf(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("elepay.flyway.mode must be 'migrate' or 'validate', not '" + raw + "'");
        }
    }

    static FlywayMigrationStrategy strategy(Mode mode) {
        return switch (mode) {
            case MIGRATE -> Flyway::migrate;
            case VALIDATE -> Flyway::validate;
        };
    }
}
