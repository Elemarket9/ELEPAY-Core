package com.elepay.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** FIX 7 / FIX 8 production boot checks: verify-full PostgreSQL, TLS Redis, mTLS custodian link, real token keys. */
class ZeroTrustTransportCheckTest {

    static MockEnvironment safe() {
        return new MockEnvironment()
                .withProperty("elepay.environment", "production")
                .withProperty("elepay.datasource.ssl-mode", "verify-full")
                .withProperty("spring.datasource.url",
                        "jdbc:postgresql://postgres:5432/elepay?sslmode=verify-full&sslrootcert=/etc/elepay/tls/ca.crt")
                .withProperty("spring.data.redis.ssl.enabled", "true")
                .withProperty("elepay.auth.native-token.signing-key", Base64.getEncoder().encodeToString(new byte[64]))
                .withProperty("elepay.auth.native-token.hs256-accept-until", "off");
    }

    @Test
    void requiresTheDefaultDatabaseHostnameVerifier() {
        for (String property : ZeroTrustTransportCheck.JDBC_URL_PROPERTIES) {
            String url = "jdbc:postgresql://postgres:5432/elepay?sslmode=verify-full&gssEncMode=disable";
            assertThat(ZeroTrustTransportCheck.problems(safe().withProperty(property,
                    url + "&sslhostnameverifier=com.example.CustomHostnameVerifier")))
                    .anyMatch(p -> p.contains(property + " must use PgJDBC's default TLS hostname verifier"));
            assertThat(ZeroTrustTransportCheck.problems(safe().withProperty(property,
                    url + "&sslhostnameverifier=org.postgresql.ssl.PGjdbcHostnameVerifier"))).isEmpty();
        }
    }

    @Test
    void aZeroTrustConfigurationPasses() {
        assertThat(ZeroTrustTransportCheck.problems(safe())).isEmpty();
        assertThat(ZeroTrustTransportCheck.problems(safe().withProperty("spring.datasource.url",
                "jdbc:postgresql://postgres:5432/elepay"))).isEmpty();
        new ZeroTrustTransportCheck(safe());
    }

    @Test
    void refusesADatabaseLinkWeakerThanVerifyFull() {
        assertThat(ZeroTrustTransportCheck.problems(safe().withProperty("elepay.datasource.ssl-mode", "prefer")))
                .anyMatch(p -> p.contains("elepay.datasource.ssl-mode must be verify-full"));
        assertThat(ZeroTrustTransportCheck.problems(new MockEnvironment().withProperty("spring.data.redis.ssl.enabled", "true")))
                .anyMatch(p -> p.contains("<unset>"));
        assertThat(ZeroTrustTransportCheck.problems(safe().withProperty("spring.datasource.url",
                "jdbc:postgresql://postgres:5432/elepay?sslmode=require")))
                .anyMatch(p -> p.contains("spring.datasource.url sets sslmode=require"));
        assertThat(ZeroTrustTransportCheck.problems(safe().withProperty("elepay.datasource.replica-url",
                "jdbc:postgresql://replica:5432/elepay?ApplicationName=x&SSLMODE=disable")))
                .anyMatch(p -> p.contains("elepay.datasource.replica-url sets sslmode=disable"));
        // The last occurrence wins in PgJDBC, so a trailing downgrade is caught.
        assertThat(ZeroTrustTransportCheck.problems(safe().withProperty("spring.datasource.url",
                "jdbc:postgresql://postgres:5432/elepay?sslmode=verify-full&sslmode=allow")))
                .anyMatch(p -> p.contains("sslmode=allow"));
        assertThat(ZeroTrustTransportCheck.problems(safe().withProperty("spring.datasource.url",
                "jdbc:postgresql://postgres:5432/elepay?sslmode=verify-full&sslfactory=org.postgresql.ssl.NonValidatingFactory")))
                .anyMatch(p -> p.contains("sslfactory"));
        assertThat(ZeroTrustTransportCheck.problems(safe().withProperty("spring.flyway.url",
                "jdbc:postgresql://postgres:5432/elepay?ssl=false")))
                .anyMatch(p -> p.contains("ssl=false"));
    }

    @Test
    void refusesRedisWithoutTls() {
        assertThat(ZeroTrustTransportCheck.problems(safe().withProperty("spring.data.redis.ssl.enabled", "false")))
                .anyMatch(p -> p.contains("spring.data.redis.ssl.enabled must be true"));
        assertThat(ZeroTrustTransportCheck.problems(safe().withProperty("spring.data.redis.url", "redis://redis:6379")))
                .anyMatch(p -> p.contains("rediss://"));
        assertThat(ZeroTrustTransportCheck.problems(safe().withProperty("spring.data.redis.url", "rediss://redis:6379")))
                .isEmpty();
    }

    @Test
    void refusesAnEnabledCustodianLinkWithoutMutualTlsAndResponseSignatures() {
        MockEnvironment env = safe().withProperty("elepay.custodian.h2h.enabled", "true");
        assertThat(ZeroTrustTransportCheck.problems(env))
                .anyMatch(p -> p.contains("key-store-path"))
                .anyMatch(p -> p.contains("trust-store-path"))
                .anyMatch(p -> p.contains("response-signing-secret is required"));
        env.withProperty("elepay.custodian.h2h.tls.key-store-path", "/run/secrets/h2h-client.p12")
                .withProperty("elepay.custodian.h2h.tls.trust-store-path", "/run/secrets/h2h-trust.p12")
                .withProperty("elepay.custodian.h2h.response-signing-secret", "short");
        assertThat(ZeroTrustTransportCheck.problems(env)).singleElement()
                .satisfies(p -> assertThat(p).contains("at least 32"));
        env.withProperty("elepay.custodian.h2h.response-signing-secret", "x".repeat(16) + "bank-response-secret-2026");
        assertThat(ZeroTrustTransportCheck.problems(env)).isEmpty();
    }

    @Test
    void refusesThrowawayTokenKeysKeyFilesOnDiskAndLongHs256Windows() {
        MockEnvironment noKey = safe().withProperty("elepay.auth.native-token.signing-key", "");
        assertThat(ZeroTrustTransportCheck.problems(noKey)).anyMatch(p -> p.contains("throwaway"));
        assertThat(ZeroTrustTransportCheck.problems(noKey.withProperty(
                "elepay.auth.native-token.signing-key-path", "/etc/elepay/native-token.pem")))
                .anyMatch(p -> p.contains("secrets-manager mount"));
        assertThat(ZeroTrustTransportCheck.problems(safe().withProperty("elepay.auth.native-token.signing-key", "")
                .withProperty("elepay.auth.native-token.signing-key-path", "/run/secrets/elepay_native_token"))).isEmpty();

        Instant now = Instant.now();
        assertThat(ZeroTrustTransportCheck.nativeTokenProblems(safe().withProperty(
                "elepay.auth.native-token.hs256-accept-until", now.plus(Duration.ofDays(30)).toString()), now))
                .anyMatch(p -> p.contains("within 7 days"));
        assertThat(ZeroTrustTransportCheck.nativeTokenProblems(safe().withProperty(
                "elepay.auth.native-token.hs256-accept-until", now.plus(Duration.ofDays(2)).toString()), now)).isEmpty();
        assertThat(ZeroTrustTransportCheck.nativeTokenProblems(safe().withProperty(
                "elepay.auth.native-token.hs256-accept-until", "soon"), now)).anyMatch(p -> p.contains("ISO-8601"));
        // Every word the token key ring reads as a closed window is accepted here too.
        for (String closed : new String[] {"off", "OFF", "none", "false"}) {
            assertThat(ZeroTrustTransportCheck.nativeTokenProblems(safe().withProperty(
                    "elepay.auth.native-token.hs256-accept-until", closed), now)).as(closed).isEmpty();
            assertThat(NativeTokenKeyRing.parseWindow(closed, true)).as(closed).isNull();
        }
    }

    @Test
    void failsClosedListingEveryProblem() {
        MockEnvironment bad = new MockEnvironment()
                .withProperty("elepay.datasource.ssl-mode", "prefer")
                .withProperty("spring.data.redis.ssl.enabled", "false");
        assertThatThrownBy(() -> new ZeroTrustTransportCheck(bad))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Zero trust transport check failed")
                .hasMessageContaining("verify-full")
                .hasMessageContaining("spring.data.redis.ssl.enabled")
                .hasMessageContaining("throwaway");
    }
}
