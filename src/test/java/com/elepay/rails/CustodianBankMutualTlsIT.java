package com.elepay.rails;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.PostgresTestBase;
import com.elepay.security.JdkTransportSecurityContextFactory;
import com.elepay.security.TestPki;
import com.elepay.security.TransportSecurityContextFactory.ClientTlsMaterial;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.ObjectMapper;

/**
 * FIX 7: the Custodian Bank host-to-host client speaks mutual TLS 1.3 with explicit trust and optional SPKI pins,
 * and never trusts a bank response (SETTLED included) whose HMAC signature is missing, wrong or stale.
 */
class CustodianBankMutualTlsIT extends PostgresTestBase {

    static final String REQUEST_SECRET = "test-h2h-request-signing-secret-0123456789";
    static final String RESPONSE_SECRET = "test-h2h-response-signing-secret-0123456789";

    enum Mode { SIGNED, UNSIGNED, BAD_SIGNATURE, WRONG_SECRET, STALE, OTHER_STATUS, OTHER_REQUEST }

    @TempDir
    static Path dir;
    static TestPki pki;
    static Path clientKeyStore;
    static Path trustStore;

    @Autowired ObjectMapper json;

    private HttpsServer server;
    private final AtomicReference<Mode> mode = new AtomicReference<>(Mode.SIGNED);
    private final AtomicReference<String> peerSubject = new AtomicReference<>();
    private final AtomicInteger hits = new AtomicInteger();

    @BeforeAll
    static void pki() throws Exception {
        pki = new TestPki();
        clientKeyStore = pki.keyStore(dir, "client.p12", pki.client, pki.ca);
        trustStore = pki.trustStore(dir, "trust.p12", pki.ca.certificate());
    }

    @BeforeEach
    void startBank() throws Exception {
        Path serverKs = pki.keyStore(dir, "server-" + UUID.randomUUID() + ".p12", pki.server, pki.ca);
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(load(serverKs), TestPki.PASSWORD);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(load(trustStore));
        SSLContext ctx = SSLContext.getInstance("TLSv1.3");
        ctx.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);

        server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(ctx) {
            @Override
            public void configure(HttpsParameters params) {
                SSLParameters p = getSSLContext().getDefaultSSLParameters();
                p.setNeedClientAuth(true);
                p.setProtocols(new String[] {"TLSv1.3"});
                params.setSSLParameters(p);
            }
        });
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            try {
                peerSubject.set(((X509Certificate) ((HttpsExchange) exchange).getSSLSession()
                        .getPeerCertificates()[0]).getSubjectX500Principal().getName());
            } catch (Exception e) {
                peerSubject.set(null);
            }
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().toString();
            String idem = exchange.getRequestHeaders().getFirst("X-Idempotency-Key");
            exchange.getRequestBody().readAllBytes();
            String body = path.contains("/balance")
                    ? "{\"availableBalancePesewas\":1000,\"ledgerBalancePesewas\":1000,\"asOf\":\"" + Instant.now() + "\"}"
                    : "{\"status\":\"SETTLED\",\"bankReference\":\"BANK-REF-1\",\"message\":\"ok\"}";
            int status = 200;
            String ts = String.valueOf(Instant.now().getEpochSecond());
            String sig = switch (mode.get()) {
                case SIGNED, UNSIGNED -> CustodianBankHostToHostClient.signResponse(ts, status, method, path, idem, body, RESPONSE_SECRET);
                case BAD_SIGNATURE -> "00".repeat(32);
                case WRONG_SECRET -> CustodianBankHostToHostClient.signResponse(ts, status, method, path, idem, body, REQUEST_SECRET);
                case STALE -> {
                    ts = String.valueOf(Instant.now().minus(Duration.ofHours(1)).getEpochSecond());
                    yield CustodianBankHostToHostClient.signResponse(ts, status, method, path, idem, body, RESPONSE_SECRET);
                }
                case OTHER_STATUS -> CustodianBankHostToHostClient.signResponse(ts, 202, method, path, idem, body, RESPONSE_SECRET);
                case OTHER_REQUEST -> CustodianBankHostToHostClient.signResponse(ts, status, method, path, "another-key", body, RESPONSE_SECRET);
            };
            if (mode.get() != Mode.UNSIGNED) {
                exchange.getResponseHeaders().add("X-Custodian-Timestamp", ts);
                exchange.getResponseHeaders().add("X-Custodian-Signature", sig);
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopBank() {
        if (server != null) {
            server.stop(0);
        }
    }

    private static KeyStore load(Path p) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(p)) {
            ks.load(in, TestPki.PASSWORD);
        }
        return ks;
    }

    private CustodianBankHostToHostClient client(ClientTlsMaterial material) {
        return new CustodianBankHostToHostClient(
                json,
                URI.create("https://127.0.0.1:" + server.getAddress().getPort()),
                new CustodianBankHostToHostClient.Credentials("ELEPAY-GH", "TRUST-ACC-001", "api-key", REQUEST_SECRET),
                CustodianBankHostToHostClient.buildHttpClient(material, null, Duration.ofSeconds(5)),
                null,
                new CustodianBankHostToHostClient.ResponseVerifier(RESPONSE_SECRET, Duration.ofMinutes(5), Clock.systemUTC()));
    }

    private static ClientTlsMaterial mutual(Set<String> pins) {
        return new ClientTlsMaterial(clientKeyStore, TestPki.PASSWORD, "PKCS12", trustStore, TestPki.PASSWORD, "PKCS12", pins);
    }

    private static CustodianBankGateway.DisbursementInstruction instruction() {
        return new CustodianBankGateway.DisbursementInstruction(
                "idem-" + UUID.randomUUID(), "TRUST-PRIMARY", 15_000L, "GHS", "bank", "GCB",
                "102030405060", "ELEPAY Operating Ltd", "revenue_sweep", "sweep");
    }

    @Test
    void mutualTlsWithSignedResponsesSettlesAndPresentsTheClientCertificate() {
        var client = client(mutual(Set.of()));
        assertThat(client.verifiesResponses()).isTrue();

        var settled = client.initiateDisbursement(instruction());
        assertThat(settled.status()).isEqualTo(CustodianBankGateway.DisbursementStatus.SETTLED);
        assertThat(settled.bankReference()).isEqualTo("BANK-REF-1");
        assertThat(peerSubject.get()).contains("CN=elepay-core-client");

        assertThat(client.queryDisbursement("idem-x", "BANK-REF-1").status())
                .isEqualTo(CustodianBankGateway.DisbursementStatus.SETTLED);
        assertThat(client.fetchTrustBalance("TRUST-PRIMARY", "GHS").availableBalancePesewas()).isEqualTo(1000L);
    }

    @Test
    void unsignedBadlySignedStaleOrMisboundResponsesAreNeverTrusted() {
        var client = client(mutual(Set.of()));
        for (Mode m : new Mode[] {Mode.UNSIGNED, Mode.BAD_SIGNATURE, Mode.WRONG_SECRET, Mode.STALE,
                Mode.OTHER_STATUS, Mode.OTHER_REQUEST}) {
            mode.set(m);
            assertThat(client.initiateDisbursement(instruction()).status())
                    .as("a SETTLED body with a %s response must not be trusted", m)
                    .isEqualTo(CustodianBankGateway.DisbursementStatus.UNKNOWN);
        }
        mode.set(Mode.UNSIGNED);
        assertThat(client.queryDisbursement("idem-x", "BANK-REF-1").status())
                .isEqualTo(CustodianBankGateway.DisbursementStatus.UNKNOWN);
        assertThatThrownBy(() -> client.fetchTrustBalance("TRUST-PRIMARY", "GHS"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("signature");
    }

    @Test
    void handshakeFailsWithoutAClientCertificateOrWithAnUntrustedServer() throws Exception {
        // No client certificate: the bank requires one, nothing reaches it, and the outcome is UNKNOWN.
        var noClientCert = client(new ClientTlsMaterial(null, null, null, trustStore, TestPki.PASSWORD, "PKCS12", Set.of()));
        assertThat(noClientCert.initiateDisbursement(instruction()).status())
                .isEqualTo(CustodianBankGateway.DisbursementStatus.UNKNOWN);

        // A client certificate from another CA is refused by the bank.
        Path rogueKs = pki.keyStore(dir, "rogue.p12", pki.rogueClient, pki.rogueCa);
        var rogue = client(new ClientTlsMaterial(rogueKs, TestPki.PASSWORD, "PKCS12", trustStore, TestPki.PASSWORD, "PKCS12", Set.of()));
        assertThat(rogue.initiateDisbursement(instruction()).status())
                .isEqualTo(CustodianBankGateway.DisbursementStatus.UNKNOWN);

        // The client trusts only its configured store: a server chaining to another CA is rejected.
        Path rogueTrust = pki.trustStore(dir, "rogue-trust.p12", pki.rogueCa.certificate());
        var wrongTrust = client(new ClientTlsMaterial(clientKeyStore, TestPki.PASSWORD, "PKCS12", rogueTrust, TestPki.PASSWORD, "PKCS12", Set.of()));
        assertThat(wrongTrust.initiateDisbursement(instruction()).status())
                .isEqualTo(CustodianBankGateway.DisbursementStatus.UNKNOWN);
        assertThat(hits.get()).isZero();
    }

    @Test
    void spkiPinsAcceptTheBankKeyAndRejectAnyOther() {
        String serverPin = JdkTransportSecurityContextFactory.spkiSha256(pki.server.certificate());
        assertThat(client(mutual(Set.of(serverPin))).initiateDisbursement(instruction()).status())
                .isEqualTo(CustodianBankGateway.DisbursementStatus.SETTLED);

        String otherPin = JdkTransportSecurityContextFactory.spkiSha256(pki.rogueCa.certificate());
        int before = hits.get();
        assertThat(client(mutual(Set.of(otherPin))).initiateDisbursement(instruction()).status())
                .isEqualTo(CustodianBankGateway.DisbursementStatus.UNKNOWN);
        assertThat(hits.get()).isEqualTo(before);
    }

    @Test
    void productionWiringFailsClosedWithoutMutualTlsOrAResponseSecret() {
        MockEnvironment prod = new MockEnvironment()
                .withProperty("elepay.environment", "production")
                .withProperty("elepay.custodian.h2h.base-url", "https://custodian.contracted-bank.com.gh")
                .withProperty("elepay.custodian.h2h.allowed-hosts", "custodian.contracted-bank.com.gh");
        assertThatThrownBy(() -> new CustodianBankHostToHostClient(json, prod, null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mutual TLS");

        prod.withProperty("elepay.custodian.h2h.tls.key-store-path", clientKeyStore.toString())
                .withProperty("elepay.custodian.h2h.tls.key-store-password", new String(TestPki.PASSWORD))
                .withProperty("elepay.custodian.h2h.tls.trust-store-path", trustStore.toString())
                .withProperty("elepay.custodian.h2h.tls.trust-store-password", new String(TestPki.PASSWORD));
        assertThatThrownBy(() -> new CustodianBankHostToHostClient(json, prod, null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("response-signing-secret");

        prod.withProperty("elepay.custodian.h2h.response-signing-secret", RESPONSE_SECRET);
        assertThat(new CustodianBankHostToHostClient(json, prod, null, null).verifiesResponses()).isTrue();

        MockEnvironment dev = new MockEnvironment();
        dev.setActiveProfiles("test");
        assertThat(CustodianBankHostToHostClient.responseVerifier(dev, false)).isNull();
        assertThat(CustodianBankHostToHostClient.tlsMaterial(dev, false)).isNull();
        assertThatThrownBy(() -> CustodianBankHostToHostClient.parsePins("not-base64!"))
                .isInstanceOf(IllegalStateException.class);
    }
}
