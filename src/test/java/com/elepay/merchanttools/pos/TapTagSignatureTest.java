package com.elepay.merchanttools.pos;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Signatures published by NXP (AN12196) and from real NTAG 424 DNA tags on their factory key of zeros. */
class TapTagSignatureTest {
    private static final byte[] FACTORY_KEY = new byte[16];

    @ParameterizedTest
    @CsvSource({
            "04DE5F1EACC040, 00003D, 94EED9EE65337086",
            "041E3C8A2D6B80, 000006, 4B00064004B0B3D3",
            "044B6A4A4E6880, 000021, 3E12626CBBFB3FB9",
            "044B6A4A4E6880, 000022, 211167FD30F03BEA",
            "044b6a4a4e6880, 000022, 211167fd30f03bea"})
    void acceptsPublishedSignatures(String uid, String counter, String mac) {
        assertThat(TapTagSignature.isValid(FACTORY_KEY, uid, counter, mac)).isTrue();
    }

    @Test
    void refusesAnythingChanged() {
        assertThat(TapTagSignature.isValid(FACTORY_KEY, "044B6A4A4E6880", "000023", "211167FD30F03BEA")).isFalse();
        assertThat(TapTagSignature.isValid(FACTORY_KEY, "044B6A4A4E6881", "000022", "211167FD30F03BEA")).isFalse();
        assertThat(TapTagSignature.isValid(FACTORY_KEY, "044B6A4A4E6880", "000022", "211167FD30F03BEB")).isFalse();
        byte[] otherKey = new byte[16];
        otherKey[0] = 1;
        assertThat(TapTagSignature.isValid(otherKey, "044B6A4A4E6880", "000022", "211167FD30F03BEA")).isFalse();
    }

    @Test
    void refusesMissingOrMalformedParts() {
        assertThat(TapTagSignature.isValid(FACTORY_KEY, null, null, null)).isFalse();
        assertThat(TapTagSignature.isValid(FACTORY_KEY, "", "000022", "211167FD30F03BEA")).isFalse();
        assertThat(TapTagSignature.isValid(FACTORY_KEY, "044B6A4A4E6880", "22", "211167FD30F03BEA")).isFalse();
        assertThat(TapTagSignature.isValid(FACTORY_KEY, "044B6A4A4E6880", "000022", "zz1167FD30F03BEA")).isFalse();
    }

    @Test
    void readsTheCounterMostSignificantFirst() {
        assertThat(TapTagSignature.counter("000100")).isEqualTo(256);
    }
}
