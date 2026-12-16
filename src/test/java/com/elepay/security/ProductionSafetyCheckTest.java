package com.elepay.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.common.DormantModules;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class ProductionSafetyCheckTest {

    MockEnvironment safe() {
        return new MockEnvironment()
                .withProperty("elepay.rails.sandbox.enabled", "false")
                .withProperty(DormantModules.PROPERTY, "false")
                .withProperty("spring.security.oauth2.resourceserver.jwt.issuer-uri", "https://id.elepay.example/realms/elepay")
                .withProperty("elepay.security.signing-secret", "Qm9kZ2V0LXJhbmRvbS1zZWNyZXQtdmFsdWUtNDJ4eXo=")
                .withProperty("elepay.vault.master-key", "o3Hc0gWk0Gk2cJ7Vq0r9b2p8Yz1mN4tE6aS5dF7gH8k=")
                .withProperty("elepay.outbound.allow-http", "false")
                .withProperty("elepay.outbound.allow-private-hosts", "false")
                .withProperty("elepay.integrity.mac-key", java.util.Base64.getEncoder().encodeToString(new byte[64]))
                .withProperty("elepay.integrity.ed25519-private-key", "configured")
                .withProperty("elepay.integrity.mldsa65-private-key", "configured")
                .withProperty("spring.security.oauth2.resourceserver.jwt.audiences", "elepay-api")
                .withProperty("server.forward-headers-strategy", "native")
                .withProperty("elepay.pos.dukpt.bdk-hex", "A1B2C3D4E5F60718293A4B5C6D7E8F90")
                .withProperty("elepay.environment", "production")
                .withProperty("elepay.public-base-url", "https://pay.platform.example")
                .withProperty("elepay.security.trusted-proxies", "10.0.0.0/8")
                .withProperty("server.tomcat.remoteip.internal-proxies", "10\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}")
                .withProperty("elepay.outbound.partner-egress.allowed-hosts", "api.partner.example")
                .withProperty("elepay.auth.security-key.rp-id", "platform.example")
                .withProperty("elepay.auth.security-key.origins", "https://console.platform.example")
                .withProperty("elepay.auth.security-key.required", "true");
    }

    @Test
    void aProperlyConfiguredProductionStarts() {
        assertThat(ProductionSafetyCheck.problems(safe())).isEmpty();
        new ProductionSafetyCheck(safe());
    }

    @Test
    void aPartnersTestSystemIsRefused() {
        for (var setting : java.util.Map.of(
                "elepay.rails.mtn.sandbox-enabled", "true",
                "elepay.rails.mtn.target-environment", "sandbox",
                "elepay.rails.card.mode", "partner-test",
                "elepay.rails.mtn.base-url", "https://sandbox.momodeveloper.mtn.com",
                "elepay.rails.ghipss.base-url", "https://gip-uat.ghipss.com",
                "elepay.custodian.h2h.base-url", "https://api.test.bank.example/v1").entrySet()) {
            assertThat(ProductionSafetyCheck.problems(safe().withProperty(setting.getKey(), setting.getValue())
                    .withProperty("elepay.outbound.partner-egress.allowed-hosts",
                            "sandbox.momodeveloper.mtn.com,gip-uat.ghipss.com,api.test.bank.example")))
                    .as(setting.toString()).hasSize(1);
        }
        assertThat(ProductionSafetyCheck.problems(safe()
                .withProperty("elepay.rails.mtn.base-url", "https://proxy.momoapi.mtn.com")
                .withProperty("elepay.rails.card.mode", "live")
                .withProperty("elepay.notifications.sms.api-url", "https://latest.contest.example")
                .withProperty("elepay.outbound.partner-egress.allowed-hosts",
                        "proxy.momoapi.mtn.com,latest.contest.example"))).isEmpty();
    }

    @Test
    void everyPartnerAddressMustAlsoBeOnTheOperatorsAllowlist() {
        var env = safe().withProperty("elepay.outbound.partner-egress.allowed-hosts", "");
        assertThat(ProductionSafetyCheck.problems(env)).as("nothing connected, nothing to allow").isEmpty();

        env.withProperty("elepay.rails.mtn.base-url", "https://momo.partner.example");
        assertThat(ProductionSafetyCheck.problems(env)).hasSize(1)
                .allMatch(p -> p.contains("momo.partner.example") && p.contains("ELEPAY_PARTNER_EGRESS_HOSTS"));

        env.withProperty("elepay.outbound.partner-egress.allowed-hosts", "sms.partner.example, MOMO.partner.example");
        assertThat(ProductionSafetyCheck.problems(env)).isEmpty();
        env.withProperty("elepay.rails.mtn.base-url", "https://momo.partner.example.attacker.example");
        assertThat(ProductionSafetyCheck.problems(env)).hasSize(1);
        env.withProperty("elepay.rails.mtn.base-url", "http://momo.partner.example");
        assertThat(ProductionSafetyCheck.problems(env)).hasSize(1).allMatch(p -> p.contains("https"));
    }

    /** A network nobody has heard of yet gets the same checks, also when it is configured by environment variable. */
    @Test
    void everyNetworkIsCheckedWhateverItsName() {
        for (String prefix : new String[] {"elepay.rails.new-network.", "ELEPAY_RAILS_NEWNETWORK_"}) {
            boolean variable = prefix.startsWith("ELEPAY");
            String url = prefix + (variable ? "BASE_URL" : "base-url");
            assertThat(ProductionSafetyCheck.problems(safe().withProperty(url, "https://pay.network.example")))
                    .hasSize(1).allMatch(p -> p.contains("pay.network.example"));
            assertThat(ProductionSafetyCheck.problems(safe().withProperty(url, "https://pay.network.example")
                    .withProperty("elepay.outbound.partner-egress.allowed-hosts", "pay.network.example"))).isEmpty();
            assertThat(ProductionSafetyCheck.problems(safe()
                    .withProperty(prefix + (variable ? "TARGET_ENVIRONMENT" : "target-environment"), "sandbox")))
                    .hasSize(1).allMatch(p -> p.contains("live environment"));
            assertThat(ProductionSafetyCheck.problems(safe()
                    .withProperty(prefix + (variable ? "CALLBACK_URL" : "callback-url"), "https://pay.platform.example/cb")))
                    .as("our own address").isEmpty();
        }
    }

    @Test
    void thePublicAddressMustBeRealAndSecure() {
        for (String url : new String[] {"", "http://pay.platform.example", "https://localhost", "http://127.0.0.1:8080", "not a url"}) {
            assertThat(ProductionSafetyCheck.problems(safe().withProperty("elepay.public-base-url", url)))
                    .as(url).hasSize(1).allMatch(p -> p.contains("ELEPAY_PUBLIC_BASE_URL"));
        }
    }

    @Test
    void theOldDefaultsAreRefused() {
        var env = safe()
                .withProperty("elepay.rails.sandbox.enabled", "true")
                .withProperty("elepay.security.dev-jwt-secret", "dev-only-secret-change-me-at-least-32-bytes")
                .withProperty("elepay.security.signing-secret", "elepay-default-signing-secret-key-32b")
                .withProperty("elepay.vault.master-key", "elepay-default-secret-card-vault-key-32b!")
                .withProperty("elepay.outbound.allow-private-hosts", "true");
        assertThat(ProductionSafetyCheck.problems(env)).hasSize(5);
        assertThatThrownBy(() -> new ProductionSafetyCheck(env)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sandbox");
    }

    @Test
    void aMissingVaultKeyOrIssuerIsRefused() {
        var env = new MockEnvironment();
        assertThat(ProductionSafetyCheck.problems(env)).anyMatch(p -> p.contains("vault"))
                .anyMatch(p -> p.contains("issuer"));
    }

    @Test
    void diskSecretFilePathsAndShortCoolingOffAreRefusedInProduction() {
        var env = safe()
                .withProperty("elepay.integrity.ed25519-private-key", "file:/etc/elepay/ed25519.pem")
                .withProperty("elepay.security.destination-cooling-off-hours", "0");
        assertThat(ProductionSafetyCheck.problems(env))
                .anyMatch(p -> p.contains("disk secret file path"))
                .anyMatch(p -> p.contains("destination-cooling-off-hours"));
    }

    @Test
    void unsafeFlywayLegacyKeyAndBlankTrustedProxiesAreRefused() {
        var env = safe()
                .withProperty("spring.flyway.clean-disabled", "false")
                .withProperty("spring.flyway.out-of-order", "true")
                .withProperty("elepay.vault.legacy-master-key", "test-fixture-card-migration-key-32bytes-only")
                .withProperty("elepay.security.trusted-proxies", "   ");
        assertThat(ProductionSafetyCheck.problems(env))
                .anyMatch(p -> p.contains("spring.flyway.clean-disabled"))
                .anyMatch(p -> p.contains("spring.flyway.out-of-order"))
                .anyMatch(p -> p.contains("elepay.vault.legacy-master-key"))
                .anyMatch(p -> p.contains("elepay.security.trusted-proxies"));

        var diskLegacy = safe()
                .withProperty("elepay.vault.legacy-master-key", "file:/etc/elepay/legacy.key");
        assertThat(ProductionSafetyCheck.problems(diskLegacy))
                .anyMatch(p -> p.contains("elepay.vault.legacy-master-key") && p.contains("disk secret file path"));
    }

    @Test
    void dormantModulesMustBeExplicitlyFalseInProduction() {
        var enabled = safe().withProperty(DormantModules.PROPERTY, "true");
        assertThat(ProductionSafetyCheck.problems(enabled))
                .anyMatch(p -> p.contains(DormantModules.PROPERTY));
        assertThatThrownBy(() -> new ProductionSafetyCheck(enabled))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(DormantModules.PROPERTY);

        var invalid = safe().withProperty(DormantModules.PROPERTY, "invalid");
        assertThat(ProductionSafetyCheck.problems(invalid))
                .anyMatch(p -> p.contains(DormantModules.PROPERTY));

        var blank = safe().withProperty(DormantModules.PROPERTY, "");
        assertThat(ProductionSafetyCheck.problems(blank))
                .anyMatch(p -> p.contains(DormantModules.PROPERTY));

        var base = safe();
        var missing = new MockEnvironment();
        for (String key : new String[]{
                "elepay.rails.sandbox.enabled", "spring.security.oauth2.resourceserver.jwt.issuer-uri",
                "elepay.security.signing-secret", "elepay.vault.master-key", "elepay.outbound.allow-http",
                "elepay.outbound.allow-private-hosts", "elepay.integrity.mac-key",
                "elepay.integrity.ed25519-private-key", "elepay.integrity.mldsa65-private-key",
                "spring.security.oauth2.resourceserver.jwt.audiences", "server.forward-headers-strategy",
                "elepay.pos.dukpt.bdk-hex", "elepay.environment", "elepay.security.trusted-proxies",
                "elepay.outbound.partner-egress.allowed-hosts"}) {
            missing.setProperty(key, base.getProperty(key));
        }
        assertThat(ProductionSafetyCheck.problems(missing))
                .anyMatch(p -> p.contains(DormantModules.PROPERTY));

        var upperFalse = safe().withProperty(DormantModules.PROPERTY, " FALSE ");
        assertThat(ProductionSafetyCheck.problems(upperFalse)).isEmpty();
        new ProductionSafetyCheck(upperFalse);
    }

    @Test
    void disablingEdgeProtectionIsRefused() {
        var env = safe().withProperty("elepay.edge.enabled", "false");
        assertThat(ProductionSafetyCheck.problems(env)).anyMatch(p -> p.contains("elepay.edge.enabled"));
    }

    @Test
    void anUnboundedOrHugeEdgeBodyCapIsRefused() {
        assertThat(ProductionSafetyCheck.problems(safe().withProperty("elepay.edge.max-body-bytes", "0")))
                .anyMatch(p -> p.contains("elepay.edge.max-body-bytes"));
        assertThat(ProductionSafetyCheck.problems(safe().withProperty("elepay.edge.max-body-bytes", "1073741824")))
                .anyMatch(p -> p.contains("elepay.edge.max-body-bytes"));
        assertThat(ProductionSafetyCheck.problems(safe().withProperty("elepay.edge.max-body-bytes", "1048576")))
                .noneMatch(p -> p.contains("elepay.edge.max-body-bytes"));
    }
}
