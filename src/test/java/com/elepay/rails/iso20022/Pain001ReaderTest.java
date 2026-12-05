package com.elepay.rails.iso20022;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.common.ApiException;
import org.junit.jupiter.api.Test;

/** Interoperability gap P-2: pain.001 bulk payout files. */
class Pain001ReaderTest {

    private static String file(String nbOfTxs, String ctrlSum, String txs) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <Document xmlns="urn:iso:std:iso:20022:tech:xsd:pain.001.001.09">
                  <CstmrCdtTrfInitn>
                    <GrpHdr><MsgId>PAYROLL-2026-12</MsgId><NbOfTxs>%s</NbOfTxs><CtrlSum>%s</CtrlSum></GrpHdr>
                    <PmtInf>%s</PmtInf>
                  </CstmrCdtTrfInitn>
                </Document>""".formatted(nbOfTxs, ctrlSum, txs);
    }

    private static final String BANK_TX = """
            <CdtTrfTxInf>
              <PmtId><EndToEndId>SAL-001</EndToEndId></PmtId>
              <Amt><InstdAmt Ccy="GHS">1500.50</InstdAmt></Amt>
              <CdtrAgt><FinInstnId><ClrSysMmbId><MmbId>GCB</MmbId></ClrSysMmbId></FinInstnId></CdtrAgt>
              <Cdtr><Nm>Ama Mensah</Nm></Cdtr>
              <CdtrAcct><Id><Othr><Id>1234567890</Id></Othr></Id></CdtrAcct>
              <RmtInf><Ustrd>December salary</Ustrd></RmtInf>
            </CdtTrfTxInf>""";

    private static final String WALLET_TX = """
            <CdtTrfTxInf>
              <PmtId><EndToEndId>SAL-002</EndToEndId></PmtId>
              <Amt><InstdAmt Ccy="GHS">200</InstdAmt></Amt>
              <CdtrAgt><FinInstnId><ClrSysMmbId><MmbId>MTN</MmbId></ClrSysMmbId></FinInstnId></CdtrAgt>
              <Cdtr><Nm>Kofi Boateng</Nm></Cdtr>
              <CdtrAcct><Id><Othr><Id>233241234567</Id><SchmeNm><Prtry>MSISDN</Prtry></SchmeNm></Othr></Id></CdtrAcct>
            </CdtTrfTxInf>""";

    @Test
    void readsBankAndWalletTransfers() {
        var f = Pain001Reader.read(file("2", "1700.50", BANK_TX + WALLET_TX));
        assertThat(f.messageId()).isEqualTo("PAYROLL-2026-12");
        assertThat(f.instructions()).hasSize(2);
        var bank = f.instructions().get(0);
        assertThat(bank.type()).isEqualTo("bank");
        assertThat(bank.network()).isEqualTo("GCB");
        assertThat(bank.amountPesewas()).isEqualTo(150_050);
        assertThat(bank.accountNumber()).isEqualTo("1234567890");
        assertThat(bank.accountName()).isEqualTo("Ama Mensah");
        var wallet = f.instructions().get(1);
        assertThat(wallet.type()).isEqualTo("momo");
        assertThat(wallet.network()).isEqualTo("mtn");
        assertThat(wallet.accountNumber()).isEqualTo("233241234567");
    }

    @Test
    void controlTotalsMustMatch() {
        assertThatThrownBy(() -> Pain001Reader.read(file("2", "1500.50", BANK_TX + WALLET_TX)))
                .isInstanceOf(ApiException.class).hasMessageContaining("CtrlSum");
        assertThatThrownBy(() -> Pain001Reader.read(file("3", "1700.50", BANK_TX + WALLET_TX)))
                .isInstanceOf(ApiException.class).hasMessageContaining("NbOfTxs");
    }

    @Test
    void refusesFractionsOfAPesewaAndOtherCurrencies() {
        assertThatThrownBy(() -> Pain001Reader.read(file("1", "1.005", BANK_TX.replace("1500.50", "1.005"))))
                .isInstanceOf(ApiException.class).hasMessageContaining("2 decimals");
        assertThatThrownBy(() -> Pain001Reader.read(file("1", "1500.50", BANK_TX.replace("Ccy=\"GHS\"", "Ccy=\"USD\""))))
                .isInstanceOf(ApiException.class).hasMessageContaining("only GHS");
    }

    @Test
    void refusesExternalEntities() {
        String xxe = """
                <?xml version="1.0"?>
                <!DOCTYPE d [<!ENTITY x SYSTEM "file:///etc/passwd">]>
                <Document xmlns="urn:iso:std:iso:20022:tech:xsd:pain.001.001.09"><GrpHdr><MsgId>&x;</MsgId></GrpHdr></Document>""";
        assertThatThrownBy(() -> Pain001Reader.read(xxe)).isInstanceOf(ApiException.class)
                .hasMessageContaining("well-formed");
    }

    @Test
    void refusesOtherDocuments() {
        assertThatThrownBy(() -> Pain001Reader.read("<Document xmlns=\"urn:iso:std:iso:20022:tech:xsd:camt.053.001.08\"/>"))
                .isInstanceOf(ApiException.class).hasMessageContaining("pain.001");
    }
}
