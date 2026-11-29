package com.elepay.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.common.ApiException;
import com.elepay.common.CustodyMode;
import com.elepay.common.DormantModules;
import com.elepay.common.PaymentCustody;
import com.elepay.identity.KillSwitchService;
import java.io.IOException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.ResourcePropertySource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

/** Non-custodial launch mode: configuration guards and runtime kill-switch behaviour, no database needed. */
class NonCustodialModeTest {

    // ---- CustodyMode ---------------------------------------------------------------------------

    @Test
    @DisplayName("Custody mode fails closed to NON_CUSTODIAL when missing and refuses unknown values")
    void custodyModeParsing() {
        assertThat(CustodyMode.parse(null)).isEqualTo(CustodyMode.NON_CUSTODIAL);
        assertThat(CustodyMode.parse("  ")).isEqualTo(CustodyMode.NON_CUSTODIAL);
        assertThat(CustodyMode.parse("custodial")).isEqualTo(CustodyMode.CUSTODIAL);
        assertThat(CustodyMode.parse("non-custodial")).isEqualTo(CustodyMode.NON_CUSTODIAL);
        assertThatThrownBy(() -> CustodyMode.parse("sometimes")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sometimes");
    }

    @Test
    @DisplayName("A non-custodial deployment is non-custodial for every merchant and refuses custodial operations")
    void paymentCustodyCeiling() {
        PaymentCustody custody = PaymentCustody.fixed(CustodyMode.NON_CUSTODIAL);
        var merchant = java.util.UUID.randomUUID();
        assertThat(custody.modeFor(merchant)).isEqualTo(CustodyMode.NON_CUSTODIAL);
        assertThatThrownBy(() -> custody.requireCustodial(merchant, "ELEPAY MoMo"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    assertThat(((ApiException) e).status()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
                    assertThat(((ApiException) e).code()).isEqualTo(PaymentCustody.ERROR_CODE);
                });
        assertThatThrownBy(() -> custody.setMerchantMode(merchant, CustodyMode.CUSTODIAL, "signed agreement", "ops"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("deployment_non_custodial"));

        PaymentCustody licensed = PaymentCustody.fixed(CustodyMode.CUSTODIAL);
        assertThatCode(() -> licensed.requireCustodial(merchant, "ELEPAY MoMo")).doesNotThrowAnyException();
    }

    // ---- NonCustodialSafetyCheck ---------------------------------------------------------------

    @Test
    @DisplayName("Startup guard: non-custodial mode refuses wallet, FX, USSD, mandates and dormant modules")
    void nonCustodialGuardRefusesCustodialModules() {
        var custodial = new MockEnvironment().withProperty(PaymentCustody.PROPERTY, "CUSTODIAL");
        assertThat(NonCustodialSafetyCheck.problems(custodial)).isEmpty();

        var missingPins = new MockEnvironment().withProperty(PaymentCustody.PROPERTY, "NON_CUSTODIAL");
        assertThat(NonCustodialSafetyCheck.problems(missingPins)).hasSize(NonCustodialSafetyCheck.MUST_BE_OFF.size());

        var pinned = pinnedOff(new MockEnvironment().withProperty(PaymentCustody.PROPERTY, "NON_CUSTODIAL"));
        assertThat(NonCustodialSafetyCheck.problems(pinned)).isEmpty();

        var walletOn = pinnedOff(new MockEnvironment().withProperty(PaymentCustody.PROPERTY, "NON_CUSTODIAL"))
                .withProperty("elepay.stage1.module.consumer-wallet.enabled", "true")
                .withProperty(DormantModules.PROPERTY, "true");
        assertThat(NonCustodialSafetyCheck.problems(walletOn))
                .anyMatch(p -> p.contains("consumer-wallet"))
                .anyMatch(p -> p.contains(DormantModules.PROPERTY));
        assertThatThrownBy(() -> new NonCustodialSafetyCheck(walletOn)).isInstanceOf(IllegalStateException.class);

        var bogus = new MockEnvironment().withProperty(PaymentCustody.PROPERTY, "maybe");
        assertThat(NonCustodialSafetyCheck.problems(bogus)).singleElement().asString().contains("maybe");
    }

    private static MockEnvironment pinnedOff(MockEnvironment env) {
        for (String flag : NonCustodialSafetyCheck.MUST_BE_OFF) {
            env.withProperty(flag, "false");
        }
        return env;
    }

    // ---- ProductionSafetyCheck: card terminal key only when custodial ----------------------------

    private static MockEnvironment safeProduction() {
        return new MockEnvironment()
                .withProperty("elepay.rails.sandbox.enabled", "false")
                .withProperty(DormantModules.PROPERTY, "false")
                .withProperty("spring.security.oauth2.resourceserver.jwt.issuer-uri", "https://id.elepay.example/realms/elepay")
                .withProperty("elepay.security.signing-secret", "Qm9kZ2V0LXJhbmRvbS1zZWNyZXQtdmFsdWUtNDJ4eXo=")
                .withProperty("elepay.vault.master-key", "o3Hc0gWk0Gk2cJ7Vq0r9b2p8Yz1mN4tE6aS5dF7gH8k=")
                .withProperty("elepay.integrity.mac-key", Base64.getEncoder().encodeToString(new byte[64]))
                .withProperty("elepay.integrity.ed25519-private-key", "configured")
                .withProperty("elepay.integrity.mldsa65-private-key", "configured")
                .withProperty("spring.security.oauth2.resourceserver.jwt.audiences", "elepay-api")
                .withProperty("server.forward-headers-strategy", "native")
                .withProperty("elepay.environment", "production")
                .withProperty("elepay.security.trusted-proxies", "10.0.0.0/8")
                .withProperty("elepay.outbound.partner-egress.allowed-hosts", "proxy.momoapi.mtn.com");
    }

    @Test
    @DisplayName("Production: the DUKPT card key is required only when ELEPAY reads cards itself (custodial)")
    void dukptKeyRequiredOnlyWhenCustodial() {
        var nonCustodialNoKey = safeProduction().withProperty(PaymentCustody.PROPERTY, "NON_CUSTODIAL");
        assertThat(ProductionSafetyCheck.problems(nonCustodialNoKey)).noneMatch(p -> p.contains("dukpt"));

        var defaultModeNoKey = safeProduction();
        assertThat(ProductionSafetyCheck.problems(defaultModeNoKey)).noneMatch(p -> p.contains("dukpt"));

        var custodialNoKey = safeProduction().withProperty(PaymentCustody.PROPERTY, "CUSTODIAL");
        assertThat(ProductionSafetyCheck.problems(custodialNoKey)).anyMatch(p -> p.contains("dukpt"));

        var publicTestKey = safeProduction().withProperty(PaymentCustody.PROPERTY, "NON_CUSTODIAL")
                .withProperty("elepay.pos.dukpt.bdk-hex", "0123456789ABCDEFFEDCBA9876543210");
        assertThat(ProductionSafetyCheck.problems(publicTestKey)).anyMatch(p -> p.contains("dukpt"));

        var invalidMode = safeProduction().withProperty(PaymentCustody.PROPERTY, "maybe");
        assertThat(ProductionSafetyCheck.problems(invalidMode)).anyMatch(p -> p.contains("maybe"));
    }

    // ---- Shipped profiles -----------------------------------------------------------------------

    private static StandardEnvironment environment(String... profiles) throws IOException {
        StandardEnvironment env = new StandardEnvironment();
        env.setActiveProfiles(profiles);
        env.getPropertySources().addFirst(
                new ResourcePropertySource("application.properties", new ClassPathResource("application.properties")));
        for (String profile : profiles) {
            String file = "application-" + profile + ".properties";
            env.getPropertySources().addFirst(new ResourcePropertySource(file, new ClassPathResource(file)));
        }
        Map<String, Object> secrets = new LinkedHashMap<>();
        secrets.put("ELEPAY_OIDC_ISSUER", "https://id.elepay.example/realms/elepay");
        secrets.put("ELEPAY_OIDC_AUDIENCE", "elepay-api");
        secrets.put("ELEPAY_VAULT_MASTER_KEY", "o3Hc0gWk0Gk2cJ7Vq0r9b2p8Yz1mN4tE6aS5dF7gH8k=");
        secrets.put("ELEPAY_INTEGRITY_MAC_KEY", Base64.getEncoder().encodeToString(new byte[64]));
        secrets.put("ELEPAY_INTEGRITY_ED25519_KEY", "configured");
        secrets.put("ELEPAY_INTEGRITY_MLDSA65_KEY", "configured");
        secrets.put("ELEPAY_TRUSTED_PROXIES", "10.0.0.0/8");
        // Deliberately no ELEPAY_POS_DUKPT_BDK: a non-custodial POS does not need one.
        env.getPropertySources().addFirst(new MapPropertySource("secrets", secrets));
        return env;
    }

    @Test
    @DisplayName("prod is non-custodial by default and the prod,pos-saas profile starts without a card key")
    void shippedProfilesAreNonCustodial() throws IOException {
        StandardEnvironment prod = environment("prod");
        assertThat(CustodyMode.parse(prod.getProperty(PaymentCustody.PROPERTY))).isEqualTo(CustodyMode.NON_CUSTODIAL);
        assertThat(NonCustodialSafetyCheck.problems(prod)).isEmpty();

        StandardEnvironment posSaas = environment("prod", "pos-saas");
        assertThat(CustodyMode.parse(posSaas.getProperty(PaymentCustody.PROPERTY))).isEqualTo(CustodyMode.NON_CUSTODIAL);
        assertThat(posSaas.getProperty("elepay.modules.merchanttools.enabled")).isEqualTo("true");
        assertThat(posSaas.getProperty("elepay.stage1.module.pos.enabled")).isEqualTo("true");
        assertThat(posSaas.getProperty("elepay.stage1.module.restaurant.enabled")).isEqualTo("true");
        assertThat(NonCustodialSafetyCheck.problems(posSaas)).isEmpty();
        assertThat(ProductionSafetyCheck.problems(posSaas)).isEmpty();
        assertThatCode(() -> new ProductionSafetyCheck(posSaas)).doesNotThrowAnyException();

        // Development and tests keep exercising the licensed code paths.
        StandardEnvironment base = new StandardEnvironment();
        base.getPropertySources().addFirst(
                new ResourcePropertySource("application.properties", new ClassPathResource("application.properties")));
        assertThat(CustodyMode.parse(base.getProperty(PaymentCustody.PROPERTY))).isEqualTo(CustodyMode.CUSTODIAL);
    }

    // ---- KillSwitchService ----------------------------------------------------------------------

    private static KillSwitchService killSwitches(CustodyMode mode) {
        KillSwitchService ks = new KillSwitchService(null, null, null, null,
                true, true, true, true, true, true, true);
        ReflectionTestUtils.setField(ks, "controlsUnreadable", false);
        ks.setPaymentCustody(PaymentCustody.fixed(mode));
        return ks;
    }

    @Test
    @DisplayName("Non-custodial: every switch that moves funds is off and cannot be re-enabled; POS and KDS stay on")
    void killSwitchesForcedOffWhenNonCustodial() {
        KillSwitchService ks = killSwitches(CustodyMode.NON_CUSTODIAL);
        for (String key : KillSwitchService.CUSTODIAL_ONLY_SWITCHES) {
            assertThat(ks.isModuleEnabled(key)).as("custodial switch %s", key).isFalse();
            assertThat(ks.status().modules()).containsEntry(key, false);
        }
        assertThat(ks.isConsumerWalletEnabled()).isFalse();
        assertThat(ks.isModuleEnabled("pos")).isTrue();
        assertThat(ks.isModuleEnabled(KillSwitchService.RESTAURANT)).isTrue();

        assertThat(ks.isRailAllowed("charge", "mtn")).isFalse();
        assertThat(ks.isRailAllowed("charge", "telecel")).isFalse();
        assertThat(ks.isRailAllowed("payout", "ghipss")).isFalse();
        assertThat(ks.isRailAllowed("refund", "mtn")).as("refunds of past payments stay open").isTrue();

        assertThatThrownBy(() -> ks.setModuleEnabled(KillSwitchService.CHECKOUT, true, "try", "ops-admin"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo(PaymentCustody.ERROR_CODE));
        assertThatCode(() -> ks.setModuleEnabled(KillSwitchService.CHECKOUT, false, "already off", "ops-admin"))
                .doesNotThrowAnyException();
        assertThatCode(() -> ks.setModuleEnabled("pos", true, "restaurant software", "ops-admin"))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Custodial (licensed): kill switches behave exactly as before")
    void killSwitchesUnchangedWhenCustodial() {
        KillSwitchService ks = killSwitches(CustodyMode.CUSTODIAL);
        for (String key : List.of(KillSwitchService.CHECKOUT, KillSwitchService.CARD_PAYMENTS,
                KillSwitchService.MTN_COLLECTIONS, KillSwitchService.MTN_PAYOUTS)) {
            assertThat(ks.isModuleEnabled(key)).isTrue();
        }
        assertThat(ks.isRailAllowed("charge", "mtn")).isTrue();
        assertThat(ks.isRailAllowed("charge", "telecel")).isTrue();
    }
}
