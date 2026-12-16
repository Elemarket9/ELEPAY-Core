package com.elepay.merchanttools.crm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.PostgresTestBase;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

class GiftCardPinLockoutIT extends PostgresTestBase {
    @Autowired GiftCardService giftCards;
    @Autowired JdbcClient db;

    record Card(UUID merchantId, String code) {}

    Card issue(String pin) {
        UUID merchantId = UUID.randomUUID();
        String code = "GC-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        giftCards.issueGiftCard(merchantId, code, pin, 50_000L, "GHS", "Efua Owusu", "+233245550001",
                OffsetDateTime.now().plusMonths(6));
        return new Card(merchantId, code);
    }

    String pinHash(Card card) {
        return db.sql("SELECT pin_hash FROM crm_gift_card WHERE merchant_id = ? AND card_code = ?")
                .params(card.merchantId(), card.code()).query(String.class).single();
    }

    int failures(Card card) {
        return db.sql("SELECT pin_failed_attempts FROM crm_gift_card WHERE merchant_id = ? AND card_code = ?")
                .params(card.merchantId(), card.code()).query(Integer.class).single();
    }

    @Test
    void pinIsStoredAsAKeyedCardBoundHash() {
        Card a = issue("4829");
        Card b = issue("4829");
        assertThat(pinHash(a)).startsWith("h2:").isNotEqualTo(legacyHash(a.code(), "4829"));
        // The same PIN on two cards gives two different hashes.
        assertThat(pinHash(a)).isNotEqualTo(pinHash(b));
    }

    @Test
    void fiveWrongPinsLockTheCardEvenForTheRightPinUntilTheLockEnds() {
        Card card = issue("4829");
        for (int i = 1; i <= 4; i++) {
            assertThatThrownBy(() -> giftCards.redeemGiftCard(card.merchantId(), card.code(), "0000", 1_000L))
                    .isInstanceOf(GiftCardService.InvalidPinException.class)
                    .hasMessageContaining("Invalid gift card PIN");
            // Each wrong PIN is committed although the call failed.
            assertThat(failures(card)).isEqualTo(i);
        }
        assertThatThrownBy(() -> giftCards.redeemGiftCard(card.merchantId(), card.code(), "0000", 1_000L))
                .isInstanceOf(GiftCardService.PinLockedException.class);
        OffsetDateTime lockedUntil = db.sql("SELECT pin_locked_until FROM crm_gift_card WHERE merchant_id = ? AND card_code = ?")
                .params(card.merchantId(), card.code()).query(OffsetDateTime.class).single();
        assertThat(lockedUntil).isAfter(OffsetDateTime.now().plusMinutes(GiftCardService.PIN_LOCK_MINUTES - 1));

        // While locked, the right PIN is refused too and the balance does not move.
        assertThatThrownBy(() -> giftCards.redeemGiftCard(card.merchantId(), card.code(), "4829", 1_000L))
                .isInstanceOf(GiftCardService.PinLockedException.class);
        assertThat(giftCards.getGiftCard(card.merchantId(), card.code()).orElseThrow().currentBalancePesewas())
                .isEqualTo(50_000L);

        // Once the lock has passed, the right PIN works and clears the record of failures.
        db.sql("UPDATE crm_gift_card SET pin_locked_until = now() - interval '1 second' WHERE merchant_id = ? AND card_code = ?")
                .params(card.merchantId(), card.code()).update();
        var redeemed = giftCards.redeemGiftCard(card.merchantId(), card.code(), "4829", 1_000L);
        assertThat(redeemed.remainingBalancePesewas()).isEqualTo(49_000L);
        assertThat(failures(card)).isZero();
        assertThat(db.sql("SELECT pin_locked_until FROM crm_gift_card WHERE merchant_id = ? AND card_code = ?")
                .params(card.merchantId(), card.code()).query(OffsetDateTime.class).optional()).isEmpty();
    }

    @Test
    void aRightPinResetsTheCountSoOnlyConsecutiveFailuresLock() {
        Card card = issue("7310");
        for (int i = 0; i < 4; i++) {
            assertThatThrownBy(() -> giftCards.redeemGiftCard(card.merchantId(), card.code(), "1111", 500L))
                    .isInstanceOf(GiftCardService.InvalidPinException.class);
        }
        giftCards.redeemGiftCard(card.merchantId(), card.code(), "7310", 500L);
        assertThat(failures(card)).isZero();
        assertThatThrownBy(() -> giftCards.redeemGiftCard(card.merchantId(), card.code(), "1111", 500L))
                .isInstanceOf(GiftCardService.InvalidPinException.class);
        assertThat(failures(card)).isEqualTo(1);
    }

    @Test
    void aCardIssuedBeforeKeyedHashingStillRedeemsAndIsMovedToTheKeyedHash() {
        Card card = issue("5521");
        db.sql("UPDATE crm_gift_card SET pin_hash = ? WHERE merchant_id = ? AND card_code = ?")
                .params(legacyHash(card.code(), "5521"), card.merchantId(), card.code()).update();

        assertThatThrownBy(() -> giftCards.redeemGiftCard(card.merchantId(), card.code(), "5522", 1_000L))
                .isInstanceOf(GiftCardService.InvalidPinException.class);
        assertThat(pinHash(card)).isEqualTo(legacyHash(card.code(), "5521"));

        var redeemed = giftCards.redeemGiftCard(card.merchantId(), card.code(), "5521", 1_000L);
        assertThat(redeemed.remainingBalancePesewas()).isEqualTo(49_000L);
        assertThat(pinHash(card)).startsWith("h2:");
        // The re-hashed PIN keeps working, and the old hash is gone for good.
        assertThat(giftCards.redeemGiftCard(card.merchantId(), card.code(), "5521", 1_000L).remainingBalancePesewas())
                .isEqualTo(48_000L);
    }

    /** What issueGiftCard stored before keyed hashing: SHA-256 with a constant salt. */
    static String legacyHash(String cardCode, String pin) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((cardCode + ":" + pin + ":elepay_gift_salt").getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
