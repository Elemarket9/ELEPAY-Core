package com.elepay.common;

import java.util.Properties;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PostgresTlsPolicyTest {
    private static final String URL = "jdbc:postgresql://db/elepay";

    @Test
    void requiresVerifiedPolicyBeforeStartingThePool() {
        var verified = new Properties();
        verified.setProperty("sslmode", "verify-full");
        verified.setProperty("gssEncMode", "disable");
        assertThatCode(() -> PostgresTlsPolicy.requireVerified(URL, verified, "Pool"))
                .doesNotThrowAnyException();
        assertThatCode(() -> PostgresTlsPolicy.requireVerified(URL + "?sslmode=verify-full&gssEncMode=disable",
                null, "Migrator")).doesNotThrowAnyException();
        assertThatThrownBy(() -> PostgresTlsPolicy.requireVerified(URL, null, "Migrator"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("verify-full");
    }
}
