package com.elepay.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

/** Flyway boot modes and the production one-shot migration runner (audit finding 6.1). */
class ElepayFlywayStrategyTest {

    @Test
    void migrateIsTheDefaultAndValidateIsAccepted() {
        assertThat(ElepayFlywayStrategy.parse(null)).isEqualTo(ElepayFlywayStrategy.Mode.MIGRATE);
        assertThat(ElepayFlywayStrategy.parse(" ")).isEqualTo(ElepayFlywayStrategy.Mode.MIGRATE);
        assertThat(ElepayFlywayStrategy.parse("migrate")).isEqualTo(ElepayFlywayStrategy.Mode.MIGRATE);
        assertThat(ElepayFlywayStrategy.parse(" Validate ")).isEqualTo(ElepayFlywayStrategy.Mode.VALIDATE);
    }

    @Test
    void anUnknownModeFailsBoot() {
        assertThatThrownBy(() -> ElepayFlywayStrategy.parse("repair"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("repair");
    }

    @Test
    void validateModeNeverMigrates() {
        Flyway flyway = mock(Flyway.class);
        ElepayFlywayStrategy.strategy(ElepayFlywayStrategy.Mode.VALIDATE).migrate(flyway);
        verify(flyway).validate();
        verify(flyway, never()).migrate();
    }

    @Test
    void migrateModeMigrates() {
        Flyway flyway = mock(Flyway.class);
        ElepayFlywayStrategy.strategy(ElepayFlywayStrategy.Mode.MIGRATE).migrate(flyway);
        verify(flyway).migrate();
        verify(flyway, never()).validate();
    }

    @Test
    void migrateOnlyIsRequestedByItsArgument() {
        assertThat(FlywayMigrateOnly.requested(new String[] {"--elepay.migrate-only"})).isTrue();
        assertThat(FlywayMigrateOnly.requested(new String[] {"--server.port=8080"})).isFalse();
        assertThat(FlywayMigrateOnly.requested(null)).isFalse();
    }

    @Test
    void migrateOnlyUsesProductionSettingsAndTheMigratorRole() {
        var config = FlywayMigrateOnly.configure(Map.of(
                "ELEPAY_DB_URL", "jdbc:postgresql://db:5432/elepay",
                "ELEPAY_FLYWAY_PASSWORD", "migrator-secret"));
        assertThat(config.getUser()).isEqualTo("elepay_migrator");
        assertThat(config.isCleanDisabled()).isTrue();
        assertThat(config.isOutOfOrder()).isFalse();
        assertThat(config.getPlaceholders()).containsEntry("elepay_least_privilege", "true");
        assertThat(config.getLocations()).extracting(Object::toString).containsExactly("classpath:db/migration");
    }

    @Test
    void migrateOnlyRequiresUrlAndPassword() {
        assertThatThrownBy(() -> FlywayMigrateOnly.configure(Map.of("ELEPAY_FLYWAY_PASSWORD", "x")))
                .hasMessageContaining("ELEPAY_DB_URL");
        assertThatThrownBy(() -> FlywayMigrateOnly.configure(Map.of("ELEPAY_DB_URL", "jdbc:postgresql://db/e")))
                .hasMessageContaining("ELEPAY_FLYWAY_PASSWORD");
    }
}
