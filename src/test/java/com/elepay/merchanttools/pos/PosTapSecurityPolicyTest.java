package com.elepay.merchanttools.pos;

import com.elepay.common.ApiException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PosTapSecurityPolicyTest {
    @Test
    void productionTapRequiresSignedTagAndSandboxStillSupportsPlainTags() {
        assertThatThrownBy(() -> PosTapService.requireSignedTag(true, false)).isInstanceOf(ApiException.class);
        assertThatCode(() -> PosTapService.requireSignedTag(true, true)).doesNotThrowAnyException();
        assertThatCode(() -> PosTapService.requireSignedTag(false, false)).doesNotThrowAnyException();
    }
}
