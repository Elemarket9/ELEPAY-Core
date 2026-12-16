package com.elepay.merchanttools.pos;

import com.elepay.PostgresTestBase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PosDukptTest extends PostgresTestBase {

    @Autowired
    private PosDukptKeyManagementService dukptService;

    @Autowired
    private JdbcClient db;

    @Test
    @DisplayName("Pillar 3: POS ANSI X9.24 DUKPT key management and PIN block encryption")
    void testPosDukptLifecycle() {
        String terminalId = "TID-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        UUID merchantId = UUID.randomUUID();

        // 1. Provision terminal
        var profile = dukptService.provisionTerminal(terminalId, merchantId, "BDK-GH-01");
        assertThat(profile).isNotNull();
        assertThat(profile.terminalId()).isEqualTo(terminalId);
        assertThat(profile.currentKsn()).hasSize(20);
        assertThat(profile.transactionCounter()).isZero();

        // 2. Step transaction keys sequentially: each key must be unique and non-reusable
        var key1 = dukptService.stepTransactionKey(terminalId);
        var key2 = dukptService.stepTransactionKey(terminalId);

        assertThat(key1.transactionCounter()).isEqualTo(1L);
        assertThat(key2.transactionCounter()).isEqualTo(2L);
        assertThat(key1.ksn()).isNotEqualTo(key2.ksn());
        assertThat(key1.transactionKeyHex()).isNotEqualTo(key2.transactionKeyHex());

        // 3. Encrypt PIN block Format 0
        var pinRes = dukptService.encryptPinBlock(terminalId, "1234", "4022341234567890");
        assertThat(pinRes).isNotNull();
        assertThat(pinRes.encryptedPinBlock()).hasSize(16);
        assertThat(pinRes.transactionCounter()).isEqualTo(3L);

        // Non-numeric PIN must be rejected
        assertThatThrownBy(() -> dukptService.encryptPinBlock(terminalId, "12A4", "4022341234567890"))
                .hasMessageContaining("numeric");

        // Re-provisioning an existing terminal must preserve and reflect persistent transaction counter
        var reProfile = dukptService.provisionTerminal(terminalId, merchantId, "BDK-GH-01");
        assertThat(reProfile.transactionCounter()).isEqualTo(3L);

        // 4. Verify encrypted_ipek is envelope-encrypted in DB
        String storedIpek = db.sql("SELECT encrypted_ipek FROM pos_terminal_dukpt_key WHERE terminal_id = :tid")
                .param("tid", terminalId).query(String.class).single();
        assertThat(storedIpek).startsWith("ENC:v2:");
    }

    @Test
    @DisplayName("Pillar 3: DUKPT verifyAndConsumeKsn enforces strict monotonicity, prefix binding, and tenant isolation")
    void testVerifyAndConsumeKsnReplayAndTenantIsolation() {
        UUID merchantId = UUID.randomUUID();
        UUID otherMerchantId = UUID.randomUUID();
        String s = UUID.randomUUID().toString().substring(0, 8);
        int inserted = 0;
        for (int attempt = 0; attempt < 20 && inserted == 0; attempt++) {
            String code = String.format("%06d", java.util.concurrent.ThreadLocalRandom.current().nextInt(100000, 1000000));
            inserted = db.sql("""
                    INSERT INTO merchant (id, legal_name, trading_name, kind, status, contact_phone, merchant_code, created_by)
                    VALUES (:id, :name, :name, 'merchant', 'active', '0240000001', :code, 'test')
                    ON CONFLICT DO NOTHING""")
                    .param("id", merchantId).param("name", "DUKPT Shop " + s).param("code", code).update();
        }
        assertThat(inserted).isEqualTo(1);
        UUID terminalUuid = UUID.randomUUID();
        db.sql("""
                INSERT INTO pos_terminal (id, merchant_id, serial_number, model, secret_key, status, created_at)
                VALUES (:id, :m, :sn, 'PAX-A920', 'sec-test', 'INACTIVE', now())""")
                .param("id", terminalUuid).param("m", merchantId).param("sn", "SN-DUKPT-" + s).update();

        var profile = dukptService.provisionTerminal(terminalUuid, merchantId, "BDK-GH-02");
        String prefix = profile.initialKsn().substring(0, 15);
        String ksn1 = prefix + "00001";
        String ksn2 = prefix + "00002";

        var tx1 = dukptService.verifyAndConsumeKsn(merchantId, terminalUuid, ksn1);
        assertThat(tx1.ksn()).isEqualTo(ksn1);
        assertThat(tx1.transactionKeyHex()).hasSize(64);

        // Replay of ksn1 must be rejected
        assertThatThrownBy(() -> dukptService.verifyAndConsumeKsn(merchantId, terminalUuid, ksn1))
                .hasMessageContaining("strictly greater");

        // Advance to ksn2 succeeds and produces a different key
        var tx2 = dukptService.verifyAndConsumeKsn(merchantId, terminalUuid, ksn2);
        assertThat(tx2.transactionKeyHex()).isNotEqualTo(tx1.transactionKeyHex());

        // Regression back to ksn1 must be rejected
        assertThatThrownBy(() -> dukptService.verifyAndConsumeKsn(merchantId, terminalUuid, ksn1))
                .hasMessageContaining("strictly greater");

        // Cross-tenant probe must be rejected with not found
        assertThatThrownBy(() -> dukptService.verifyAndConsumeKsn(otherMerchantId, terminalUuid, prefix + "00003"))
                .hasMessageContaining("not found");

        // Mismatched prefix must be rejected
        assertThatThrownBy(() -> dukptService.verifyAndConsumeKsn(merchantId, terminalUuid, "FFFFFFFFFFFFFFF00003"))
                .hasMessageContaining("prefix");
    }
}
