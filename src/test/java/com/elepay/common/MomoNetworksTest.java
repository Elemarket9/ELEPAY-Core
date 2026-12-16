package com.elepay.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class MomoNetworksTest {
    @Test
    void respectsOperatorOrderAndRemovesDuplicates() {
        assertThat(MomoNetworks.parse(" BETA, alpha, beta, ")).containsExactly("beta", "alpha");
    }

    @Test
    void anEmptyOverrideCannotSilentlyEnableTheDefaultNetworks() {
        assertThatThrownBy(() -> MomoNetworks.parse(" , ")).isInstanceOf(IllegalArgumentException.class);
    }
}
