package com.elepay.rails;

import java.net.URI;
import java.net.http.HttpClient;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CardAcquiringRailTest {

    private static final URI HTTPS_ACQUIRER = URI.create("https://acquirer.example");

    private static CardAcquiringRail rail(CardAcquiringRail.ExecutionMode mode, URI url, String id,
                                         String outboundSecret, String callbackSecret, HttpClient client) {
        return new CardAcquiringRail(mode, url, id, outboundSecret, callbackSecret, null, null,
                null, null, new ObjectMapper(), client);
    }

    @Test
    void disabledOrAbsentConfigurationDoesNotRegisterTheProductionAdapter() {
        var context = new ApplicationContextRunner().withUserConfiguration(CardAcquiringRail.class);
        context.run(ctx -> assertThat(ctx).doesNotHaveBean(CardAcquiringRail.class));
        context.withPropertyValues("elepay.rails.card.enabled=false")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(CardAcquiringRail.class));
    }

    @Test
    void enabledBeanAdvertisesCardOnlyAfterAllLivePropertiesAreSet() {
        var context = new ApplicationContextRunner()
                .withUserConfiguration(CardAcquiringRail.class)
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withBean(NetworkHealthDetector.class, () -> new NetworkHealthDetector(null))
                .withBean(CardTokenVault.class, () -> org.mockito.Mockito.mock(CardTokenVault.class))
                .withBean(com.elepay.cards.NetworkTokenService.class,
                        () -> org.mockito.Mockito.mock(com.elepay.cards.NetworkTokenService.class))
                .withBean(CustodianBankBackstopService.class,
                        () -> org.mockito.Mockito.mock(CustodianBankBackstopService.class))
                .withPropertyValues(
                        "elepay.rails.card.enabled=true",
                        "elepay.rails.card.mode=live",
                        "elepay.rails.card.acquirer-url=" + HTTPS_ACQUIRER,
                        "elepay.rails.card.acquirer-id=fixture-id",
                        "elepay.rails.card.acquirer-secret=fixture-api-secret");
        context.run(ctx -> {
            assertThat(ctx).hasSingleBean(CardAcquiringRail.class);
            assertThat(ctx.getBean(CardAcquiringRail.class).supports("charge", "card", "card")).isFalse();
        });
        context.withPropertyValues("elepay.rails.card.webhook-secret=fixture-callback-secret")
                .run(ctx -> {
                    var bean = ctx.getBean(CardAcquiringRail.class);
                    assertThat(new RailRegistry(List.of(bean), "").select("charge", "card", "card"))
                            .isEqualTo("card");
                });
    }

    @Test
    void completeLiveAdapterIsSelectableForChargesAndSupportsCardAndNfcRefunds() {
        CardAcquiringRail rail = rail(CardAcquiringRail.ExecutionMode.LIVE, HTTPS_ACQUIRER,
                "fixture-id", "fixture-api-secret", "fixture-callback-secret", null);
        assertThat(rail.name()).isEqualTo("card");
        assertThat(rail.isConfigured()).isTrue();
        assertThat(rail.supports("charge", "card", "visa")).isTrue();
        assertThat(rail.supports("charge", "nfc", "mastercard")).isTrue();
        assertThat(rail.supports("refund", "card", "visa")).isTrue();
        assertThat(rail.supports("payout", "card", "visa")).isFalse();
        assertThat(new RailRegistry(List.of(rail), "").select("charge", "card", "card")).isEqualTo("card");
    }

    @Test
    void incompleteLiveAdapterIsNotSelectableAndNeverSendsACharge() {
        HttpClient client = org.mockito.Mockito.mock(HttpClient.class);
        var incomplete = List.of(
                rail(CardAcquiringRail.ExecutionMode.LIVE, null, "fixture-id", "api", "callback", client),
                rail(CardAcquiringRail.ExecutionMode.LIVE, HTTPS_ACQUIRER, " ", "api", "callback", client),
                rail(CardAcquiringRail.ExecutionMode.LIVE, HTTPS_ACQUIRER, "fixture-id", " ", "callback", client),
                rail(CardAcquiringRail.ExecutionMode.LIVE, HTTPS_ACQUIRER, "fixture-id", "api", " ", client),
                rail(CardAcquiringRail.ExecutionMode.LIVE, URI.create("http://acquirer.example"),
                        "fixture-id", "api", "callback", client)
        );
        for (var rail : incomplete) {
            assertThat(rail.isConfigured()).isFalse();
            assertThat(rail.supports("charge", "card", "card")).isFalse();
            assertThat(rail.supports("charge", "nfc", "card")).isFalse();
            assertThatThrownBy(() -> new RailRegistry(List.of(rail), "").select("charge", "card", "card"))
                    .isInstanceOf(com.elepay.common.ApiException.class);
            assertThat(rail.charge(new PaymentRail.Charge("ref-1", 5000L, "GHS", "card",
                    null, null, null, null, null, null)).status()).isEqualTo(PaymentRail.Status.UNAVAILABLE);
        }
        org.mockito.Mockito.verifyNoInteractions(client);
    }

    @Test
    void callbackConfigurationLossDoesNotStrandExistingRefunds() {
        var rail = rail(CardAcquiringRail.ExecutionMode.LIVE, HTTPS_ACQUIRER,
                "fixture-id", "api", "", null);
        assertThat(rail.supports("charge", "card", "card")).isFalse();
        assertThat(rail.supports("refund", "card", "card")).isTrue();
        assertThat(rail.callbacksAreAuthoritative()).isFalse();
    }

    @Test
    void productionRejectsNonLiveModesButConfiguredPartnerTestingRemainsAvailableOutsideProduction() {
        var prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        var test = new MockEnvironment();
        test.setActiveProfiles("test");
        for (var mode : List.of(CardAcquiringRail.ExecutionMode.PARTNER_TEST, CardAcquiringRail.ExecutionMode.SANDBOX)) {
            assertThatThrownBy(() -> CardAcquiringRail.permitted(mode, prod)).isInstanceOf(IllegalStateException.class);
            assertThat(CardAcquiringRail.permitted(mode, test)).isEqualTo(mode);
        }
        var testAdapter = rail(CardAcquiringRail.ExecutionMode.PARTNER_TEST, HTTPS_ACQUIRER,
                "fixture-id", "fixture-api-secret", "", null);
        assertThat(testAdapter.supports("charge", "card", "card")).isTrue();
        assertThat(testAdapter.callbacksAreAuthoritative()).isFalse();
    }

    @Test
    void verifyCallbackFailsClosedWithoutWebhookSecret() {
        CardAcquiringRail rail = new CardAcquiringRail(
                CardAcquiringRail.ExecutionMode.LIVE,
                URI.create("https://acquirer.example.com"), "acq-1", "sec-1", "",
                null, null, null, null,
                new ObjectMapper(), null
        );
        assertThat(rail.callbacksAreAuthoritative()).isFalse();
        assertThatThrownBy(() -> rail.verifyCallback(java.util.Map.of(), "{}"))
                .isInstanceOf(PaymentRail.InvalidCallbackException.class);
    }

    @Test
    void nonLiveCallbacksAreNeverAuthoritative() {
        CardAcquiringRail rail = new CardAcquiringRail(
                CardAcquiringRail.ExecutionMode.PARTNER_TEST,
                URI.create("https://acquirer.example.com"), "acq-1", "sec-1", "wh-secret",
                null, null, null, null,
                new ObjectMapper(), null
        );
        assertThat(rail.callbacksAreAuthoritative()).isFalse();
    }

    @Test
    void rejectsExpiredCardTokenWithoutCallingAcquirer() {
        CardTokenVault mockVault = org.mockito.Mockito.mock(CardTokenVault.class);
        var expiredCard = new CardTokenVault.TokenizedCard(
                java.util.UUID.randomUUID(), "tok_card_expired", null,
                "408408******4081", "visa", "debit", "Test Bank",
                1, 2020, "Test User", "active", java.time.OffsetDateTime.now()
        );
        org.mockito.Mockito.when(mockVault.findByToken("tok_card_expired"))
                .thenReturn(java.util.Optional.of(expiredCard));

        CardAcquiringRail rail = new CardAcquiringRail(
                CardAcquiringRail.ExecutionMode.LIVE,
                URI.create("https://acquirer.example.com"), "acq-1", "sec-1", "wh-sec",
                mockVault, null, null, null,
                new ObjectMapper(), null
        );
        PaymentRail.Result res = rail.charge(new PaymentRail.Charge(
                "ref-exp", 5000L, "GHS", "card", null, "tok_card_expired", "a@b.com", "Kwame", "Test", null
        ));
        assertThat(res.status()).isEqualTo(PaymentRail.Status.FAILED);
        assertThat(res.message()).contains("expired");
        org.mockito.Mockito.verify(mockVault, org.mockito.Mockito.never()).decryptPanForRail(org.mockito.Mockito.anyString());
    }
}
