package com.elepay.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

class RuntimeModeTest {
    private static MockEnvironment profiles(String... active) {
        var env = new MockEnvironment();
        env.setActiveProfiles(active);
        return env;
    }

    @ParameterizedTest
    @ValueSource(strings = {"dev", "test", "sandbox", "SANDBOX"})
    void thePackagedApplicationRefusesTestProfilesAndIsAlwaysProduction(String profile) {
        assertThatThrownBy(() -> RuntimeMode.refuseTestProfiles(List.of("prod", profile), false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(profile);
        assertThat(RuntimeMode.isProduction(profiles(profile), false)).isTrue();
        assertThatThrownBy(() -> RuntimeMode.requireTestClasspath("helper", false))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void thePackagedApplicationAcceptsItsOwnProfiles() {
        assertThatCode(() -> RuntimeMode.refuseTestProfiles(List.of("prod", "pos-saas", "pilot"), false))
                .doesNotThrowAnyException();
    }

    @Test
    void onTheTestClasspathOnlyAnExplicitTestProfileIsNotProduction() {
        assertThat(RuntimeMode.isProduction(profiles("test"), true)).isFalse();
        assertThat(RuntimeMode.isProduction(profiles("sandbox", "dev"), true)).isFalse();
        assertThat(RuntimeMode.isProduction(profiles(), true)).isTrue();
        assertThat(RuntimeMode.isProduction(null, true)).isTrue();
        assertThat(RuntimeMode.isProduction(profiles("pilot"), true)).isTrue();
        assertThat(RuntimeMode.isProduction(profiles("prod", "test"), true)).isTrue();
        assertThat(RuntimeMode.isProduction(profiles("test").withProperty("elepay.environment", "production"), true)).isTrue();
    }
}
