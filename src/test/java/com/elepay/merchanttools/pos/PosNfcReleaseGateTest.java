package com.elepay.merchanttools.pos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.common.ApiException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.env.MockEnvironment;

class PosNfcReleaseGateTest {
    @Test
    void productionDoesNotProvisionKeysOrRouteLegacyReaderRequestsToOnlineCheckout() {
        var environment = new MockEnvironment();
        environment.setActiveProfiles("production", "sandbox");
        var controller = new PosNfcController(null, null, null, null, null, null, environment);
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> controller.provisionDukpt(id, null))
                .isInstanceOfSatisfying(ApiException.class, error -> {
                    assertThat(error.status()).isEqualTo(HttpStatus.FORBIDDEN);
                    assertThat(error.code()).isEqualTo("direct_card_reader_unavailable");
                });
        assertThatThrownBy(() -> controller.nfcTap(id, "idempotency-key", null))
                .isInstanceOfSatisfying(ApiException.class, error ->
                        assertThat(error.code()).isEqualTo("direct_card_reader_unavailable"));
    }
}
