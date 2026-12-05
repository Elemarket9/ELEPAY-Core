package com.elepay.payout;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.ledger.Ledger;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Interoperability gaps P-1 (camt.053 statements) and P-2 (pain.001 bulk payouts) through the HTTP API. */
class IsoPartnerApiIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired Ledger ledger;
    @Autowired JdbcClient db;

    TestApi api;
    String owner;
    UUID merchant;

    @BeforeEach
    void setUp() {
        api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String ops = api.token("ops-" + s, "ops");
        owner = api.token("iso-owner-" + s);
        merchant = UUID.fromString(api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Payroll Co " + s,
                "tradingName", "Payroll Co " + s, "kind", "merchant", "contactPhone", "0241234567")).body().get("id").asString());
        api.call("POST", "/v1/ops/merchants/" + merchant + "/review", ops, null, Map.of("decision", "approve"));
        ledger.post(Ledger.Posting.of("test-funding", s, "platform_funding", List.of(
                Ledger.Leg.debit(Ledger.clearing("sandbox"), 100_000),
                Ledger.Leg.credit(Ledger.code("merchant", merchant, "available", "GHS"), 100_000))));
        for (String[] d : List.of(new String[]{"bank", "GCB", "1234567890", "Ama Mensah"},
                new String[]{"momo", "mtn", "233245550005", "Kofi Boateng"})) {
            db.sql("""
                    INSERT INTO settlement_destination
                        (id, owner_type, owner_id, type, network, account_number, account_name, verification, verified_name, status, created_by, cooling_off_until)
                    VALUES (:id, 'merchant', :m, :t, :n, :a, :name, 'verified', :name, 'active', 'test', now() - interval '1 hour')""")
                    .param("id", UUID.randomUUID()).param("m", merchant).param("t", d[0]).param("n", d[1])
                    .param("a", d[2]).param("name", d[3]).update();
        }
    }

    @Test
    void pain001FileBecomesAPayoutBatch() throws Exception {
        String xml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <Document xmlns="urn:iso:std:iso:20022:tech:xsd:pain.001.001.09">
                  <CstmrCdtTrfInitn>
                    <GrpHdr><MsgId>PAY-%s</MsgId><NbOfTxs>2</NbOfTxs><CtrlSum>150.00</CtrlSum></GrpHdr>
                    <PmtInf>
                      <CdtTrfTxInf>
                        <PmtId><EndToEndId>E2E-1</EndToEndId></PmtId>
                        <Amt><InstdAmt Ccy="GHS">100.00</InstdAmt></Amt>
                        <CdtrAgt><FinInstnId><ClrSysMmbId><MmbId>GCB</MmbId></ClrSysMmbId></FinInstnId></CdtrAgt>
                        <Cdtr><Nm>Ama Mensah</Nm></Cdtr>
                        <CdtrAcct><Id><Othr><Id>1234567890</Id></Othr></Id></CdtrAcct>
                      </CdtTrfTxInf>
                      <CdtTrfTxInf>
                        <PmtId><EndToEndId>E2E-2</EndToEndId></PmtId>
                        <Amt><InstdAmt Ccy="GHS">50</InstdAmt></Amt>
                        <CdtrAgt><FinInstnId><ClrSysMmbId><MmbId>MTN</MmbId></ClrSysMmbId></FinInstnId></CdtrAgt>
                        <Cdtr><Nm>Kofi Boateng</Nm></Cdtr>
                        <CdtrAcct><Id><Othr><Id>0245550005</Id><SchmeNm><Prtry>MSISDN</Prtry></SchmeNm></Othr></Id></CdtrAcct>
                      </CdtTrfTxInf>
                    </PmtInf>
                  </CstmrCdtTrfInitn>
                </Document>""".formatted(UUID.randomUUID().toString().substring(0, 6));
        var res = api.http.post().uri("/v1/merchants/" + merchant + "/payout-batches/pain001")
                .header("Authorization", "Bearer " + owner).header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "application/xml").body(xml)
                .exchange((req, r) -> new Object[]{r.getStatusCode().value(), new String(r.getBody().readAllBytes())});
        assertThat((int) res[0]).as((String) res[1]).isEqualTo(200);
        JsonNode batch = new ObjectMapper().readTree((String) res[1]);
        assertThat(batch.get("items")).hasSize(2);
        assertThat(batch.get("total").asLong()).isEqualTo(15_000);
    }

    @Test
    void camt053StatementCoversTheSettledBalance() {
        LocalDate today = LocalDate.now(java.time.ZoneOffset.UTC);
        var res = api.http.get().uri("/v1/merchants/" + merchant + "/statements/camt053?from=" + today + "&to=" + today)
                .header("Authorization", "Bearer " + owner)
                .exchange((req, r) -> new Object[]{r.getStatusCode().value(), new String(r.getBody().readAllBytes())});
        assertThat((int) res[0]).as((String) res[1]).isEqualTo(200);
        String xml = (String) res[1];
        assertThat(xml).contains("urn:iso:std:iso:20022:tech:xsd:camt.053.001.08").contains("1000.00").contains("CRDT");
    }
}
