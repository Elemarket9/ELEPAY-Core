package com.elepay.rails;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.elepay.common.qr.EmvcoQr;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Interoperability gaps B-1, B-2, M-1, M-2, Q-1, Q-2, Q-3 on the GhIPSS rail and routing. */
class GhipssInteroperabilityTest {
    private final ObjectMapper json = new ObjectMapper();
    private HttpServer server;
    private final AtomicReference<String> lastTransfer = new AtomicReference<>();

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private GhipssInstantPayRail rail(boolean fallback, String transferReply, String nameReply) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/gip/v1/transfer", ex -> {
            lastTransfer.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] b = transferReply.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        server.createContext("/gip/v1/name-enquiry", ex -> {
            byte[] b = nameReply.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        server.start();
        var rail = new GhipssInstantPayRail(json, mock(NetworkHealthDetector.class),
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                new GhipssInstantPayRail.Credentials("ELEPAY01", "key", "secret", "hook"), null);
        rail.configureInteroperability("mtn=MTNMM,telecel=TCLMM", fallback, "gh.com.ghipss.ghqr", "Kumasi", "5812");
        return rail;
    }

    private static final String OK = """
            {"responseCode":"00","gipTransactionId":"GIP-1"}""";

    @Test
    void bankPayoutsCarryTheReceivingBankAndRequireOne() throws Exception {
        var rail = rail(false, OK, "{}");
        var result = rail.payout(new PaymentRail.Payout("PO-1", 10_000, "GHS", "bank", "GCB", "1234567890",
                "Ama Mensah", "Salary"));
        assertThat(result.status()).isEqualTo(PaymentRail.Status.SUCCEEDED);
        JsonNode sent = json.readTree(lastTransfer.get());
        assertThat(sent.path("destinationInstitutionCode").asString()).isEqualTo("GCB");
        assertThat(sent.path("destinationType").asString()).isEqualTo("BANK");

        assertThat(rail.supports("payout", "bank", "ghipss")).as("a payout must name the bank").isFalse();
        assertThat(rail.supports("payout", "bank", null)).isFalse();
    }

    @Test
    void walletPayoutsGoThroughGhipssOnlyWhenEnabledAndMapped() throws Exception {
        var off = rail(false, OK, "{}");
        assertThat(off.supports("payout", "momo", "mtn")).isFalse();
        server.stop(0);

        var on = rail(true, OK, "{}");
        assertThat(on.supports("payout", "momo", "mtn")).isTrue();
        assertThat(on.supports("payout", "momo", "airteltigo")).as("no institution code configured").isFalse();
        assertThat(on.supports("charge", "momo", "mtn")).as("MMI is a credit push").isFalse();

        var result = on.payout(new PaymentRail.Payout("PO-2", 5_000, "GHS", "momo", "mtn", "233241234567",
                "Kofi Boateng", "Payout"));
        assertThat(result.status()).isEqualTo(PaymentRail.Status.SUCCEEDED);
        JsonNode sent = json.readTree(lastTransfer.get());
        assertThat(sent.path("destinationInstitutionCode").asString()).isEqualTo("MTNMM");
        assertThat(sent.path("destinationType").asString()).isEqualTo("MOBILE_MONEY");
    }

    @Test
    void refundsAreSentBackAsACreditTransfer() throws Exception {
        var rail = rail(false, OK, "{}");
        var result = rail.refund(new PaymentRail.Refund("RF-1", "CO-1", "GIP-CO-1", 2_500, "GHS", "0011223344", "GCB"));
        assertThat(result.status()).isEqualTo(PaymentRail.Status.SUCCEEDED);
        assertThat(json.readTree(lastTransfer.get()).path("destinationInstitutionCode").asString()).isEqualTo("GCB");

        var unknownOrigin = rail.refund(new PaymentRail.Refund("RF-2", "CO-2", null, 2_500, "GHS", "0011223344", null));
        assertThat(unknownOrigin.status()).as("fails clearly instead of staying unknown for ever")
                .isEqualTo(PaymentRail.Status.FAILED);
    }

    @Test
    void nameEnquiryReturnsTheRegisteredNameOrNotFound() throws Exception {
        var rail = rail(false, OK, """
                {"responseCode":"00","accountName":"AMA SERWAA MENSAH"}""");
        var found = rail.nameEnquiry("GCB", "BANK", "1234567890");
        assertThat(found.outcome()).isEqualTo(NameVerification.Outcome.VERIFIED);
        assertThat(found.name()).isEqualTo("AMA SERWAA MENSAH");

        assertThat(GhipssInstantPayRail.parseNameEnquiry(json.readTree("{\"responseCode\":\"25\"}")).outcome())
                .isEqualTo(NameVerification.Outcome.NOT_FOUND);
        assertThat(GhipssInstantPayRail.parseNameEnquiry(json.readTree("{\"responseCode\":\"91\"}")).outcome())
                .isEqualTo(NameVerification.Outcome.UNAVAILABLE);
    }

    @Test
    void ghqrShowsTheMerchantAndTheConfiguredScheme() throws Exception {
        var rail = rail(false, OK, "{}");
        var result = rail.charge(new PaymentRail.Charge("CO-REF-9", 1_250, "GHS", "ghqr", null, null, null,
                "Customer Name", "Kofi's Chop Bar CO-REF-9", null));
        String payload = result.redirectUrl();
        var decoded = EmvcoQr.decode(payload);
        assertThat(decoded.valid()).isTrue();
        assertThat(decoded.merchantName()).isEqualTo("Kofi's Chop Bar");
        assertThat(decoded.merchantName()).doesNotContain("Customer");
        assertThat(payload).contains("gh.com.ghipss.ghqr").contains("Kumasi").contains("5812");
        assertThat(decoded.additionalData()).containsEntry("05", "CO-REF-9");
    }

    @Test
    void registryRoutesGhqrAndFallsBackToGhipssForWallets() throws Exception {
        var ghipss = rail(true, OK, "{}");
        RailRegistry registry = new RailRegistry(List.of(ghipss), "");
        assertThat(registry.select("charge", "ghqr", null)).isEqualTo("ghipss");
        assertThat(registry.select("payout", "momo", "mtn"))
                .as("no MTN adapter connected: GhIPSS mobile money interoperability").isEqualTo("ghipss");
    }
}
