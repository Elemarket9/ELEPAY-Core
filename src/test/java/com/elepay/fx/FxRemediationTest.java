package com.elepay.fx;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.common.ApiException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class FxRemediationTest {

    @Test
    void mon5UpsertCorridorRejectsFeeBps10000AndInvalidBounds() {
        FxService fx = new FxService(null, null, List.of(), null, null, null, null, null,
                null, null, null, null, null, null);

        FxService.Corridor fullMargin = new FxService.Corridor("C1", "outbound", "GH", "US",
                "GHS", "USD", "wallet", "bank", "sandbox", 0, 10_000, 100, 10_000, 300, 60, true);
        assertThatThrownBy(() -> fx.upsertCorridor(fullMargin, "ops"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(api.code()).isEqualTo("invalid_margin");
                });

        FxService.Corridor invertedBounds = new FxService.Corridor("C2", "outbound", "GH", "US",
                "GHS", "USD", "wallet", "bank", "sandbox", 0, 100, 10_000, 100, 300, 60, true);
        assertThatThrownBy(() -> fx.upsertCorridor(invertedBounds, "ops"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("invalid_amount_bounds"));

        FxService.Corridor sameCurrency = new FxService.Corridor("C3", "outbound", "GH", "GH",
                "GHS", "GHS", "wallet", "bank", "sandbox", 0, 100, 100, 10_000, 300, 60, true);
        assertThatThrownBy(() -> fx.upsertCorridor(sameCurrency, "ops"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("invalid_currency_pair"));
    }

    @Test
    void mon6DualReconciliationRejectsNullOrBlankReference() {
        FxDualReconciliationService recon = new FxDualReconciliationService(null, null, null, null, null);
        var nullRefLine = new FxDualReconciliationService.DualStatementLine(
                null, "GHS", 1000, "USD", 65, 0, "GHS", "paid");
        assertThatThrownBy(() -> recon.reconcileDual("sandbox", "2026-12-12", "GHS", "USD",
                0L, List.of(nullRefLine), "ops"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(api.code()).isEqualTo("invalid_statement_line");
                });
    }

    @Test
    void mon9RoutingRejectsNonPositiveAmount() {
        FxRoutingService routing = new FxRoutingService(null);
        assertThatThrownBy(() -> routing.rankRoutes("GHS-USD", 0))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(api.code()).isEqualTo("invalid_amount");
                });
        assertThatThrownBy(() -> routing.rankRoutes("GHS-USD", -50_000))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo("invalid_amount"));
    }
}
