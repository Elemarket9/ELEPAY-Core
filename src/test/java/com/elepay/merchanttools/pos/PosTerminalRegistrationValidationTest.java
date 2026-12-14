package com.elepay.merchanttools.pos;

import com.elepay.common.ApiException;
import java.math.BigDecimal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Bad terminal registration input is a clear 400, never a database constraint violation (409/500). */
class PosTerminalRegistrationValidationTest {

    @Test
    @DisplayName("Connection type is normalized to the values the database accepts")
    void connectionTypeNormalized() {
        assertThat(PosTerminalService.connectionType("network")).isEqualTo("NETWORK");
        assertThat(PosTerminalService.connectionType(" wireless-phone ")).isEqualTo("WIRELESS_PHONE");
        assertThat(PosTerminalService.connectionType("Wired phone")).isEqualTo("WIRED_PHONE");
        assertThat(PosTerminalService.connectionType("WIFI")).isEqualTo("NETWORK");
        assertThat(PosTerminalService.connectionType("ethernet")).isEqualTo("NETWORK");
        assertThat(PosTerminalService.connectionType("mobile data")).isEqualTo("WIRELESS_PHONE");
        assertThat(PosTerminalService.connectionType(null)).isNull();
        assertThat(PosTerminalService.connectionType("  ")).isNull();
    }

    @Test
    @DisplayName("Unknown connection types are rejected with invalid_connection_type")
    void unknownConnectionTypeRejected() {
        assertThatThrownBy(() -> PosTerminalService.connectionType("CARRIER_PIGEON"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("NETWORK, WIRED_PHONE or WIRELESS_PHONE");
    }

    @Test
    @DisplayName("Coordinates must be numeric and in range")
    void coordinatesValidated() {
        assertThat(PosTerminalService.coordinate("5.556", "latitude", 90)).isEqualByComparingTo(new BigDecimal("5.556"));
        assertThat(PosTerminalService.coordinate(null, "latitude", 90)).isNull();
        assertThatThrownBy(() -> PosTerminalService.coordinate("abc", "latitude", 90)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> PosTerminalService.coordinate("91", "latitude", 90)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> PosTerminalService.coordinate("-180.5", "longitude", 180)).isInstanceOf(ApiException.class);
    }
}
