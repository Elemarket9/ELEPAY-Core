package com.elepay.security.pqc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.rails.CustodianBankHostToHostClient;
import com.elepay.security.JdkTransportSecurityContextFactory;
import com.elepay.security.TransportSecurityContextFactory.ClientTlsMaterial;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The custodian bank link uses the JDK HttpClient. These tests drive that exact client, built by
 * {@link CustodianBankHostToHostClient#buildHttpClient}, through the post-quantum factory against a BCJSSE server that
 * accepts only X25519MLKEM768 and demands a client certificate: a successful call proves hybrid key exchange and mTLS.
 */
class PostQuantumTransportSecurityContextFactoryTest {
    private static final char[] PASSWORD = "test-only".toCharArray();

    @TempDir Path dir;

    private record Pki(KeyStore serverKeys, KeyStore serverTrust, Path clientKeys, Path clientTrust,
                       X509Certificate serverCert) {}

    private Pki pki() throws Exception {
        KeyPair server = ec();
        KeyPair client = ec();
        X509Certificate serverCert = PostQuantumTlsContextFactoryTest.selfSigned("localhost", server);
        X509Certificate clientCert = PostQuantumTlsContextFactoryTest.selfSigned("elepay-client", client);
        KeyStore serverKeys = keys(server, serverCert);
        KeyStore serverTrust = trust(clientCert);
        Path clientKeys = write(keys(client, clientCert), "client-keys.p12");
        Path clientTrust = write(trust(serverCert), "client-trust.p12");
        return new Pki(serverKeys, serverTrust, clientKeys, clientTrust, serverCert);
    }

    @Test
    void theBankLinkHttpClientCompletesAHybridOnlyMutualTlsCall() throws Exception {
        Pki pki = pki();
        SSLContext server = new PostQuantumTlsContextFactory(List.of("X25519MLKEM768"), true)
                .create(pki.serverKeys(), PASSWORD, pki.serverTrust());
        var factory = new PostQuantumTransportSecurityContextFactory(CryptoSuites.defaults());
        var material = new ClientTlsMaterial(pki.clientKeys(), PASSWORD, "PKCS12", pki.clientTrust(), PASSWORD, "PKCS12",
                Set.of(JdkTransportSecurityContextFactory.spkiSha256(pki.serverCert())));

        String seenClient = serveOnce(server, port -> {
            var http = CustodianBankHostToHostClient.buildHttpClient(material, factory, Duration.ofSeconds(5));
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("https://localhost:" + port + "/ping"))
                    .version(java.net.http.HttpClient.Version.HTTP_1_1).timeout(Duration.ofSeconds(10)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(r.body()).isEqualTo("ok");
        });

        assertThat(seenClient).isEqualTo("CN=elepay-client");
        assertThat(factory.name()).contains("X25519MLKEM768");
        assertThat(factory.clientParameters().getNamedGroups()).startsWith("X25519MLKEM768");
        assertThat(factory.clientParameters().getProtocols()).containsExactly("TLSv1.3");
    }

    @Test
    void aWrongSpkiPinIsRefusedEvenWhenTheChainIsTrusted() throws Exception {
        Pki pki = pki();
        SSLContext server = new PostQuantumTlsContextFactory(List.of("X25519MLKEM768"), true)
                .create(pki.serverKeys(), PASSWORD, pki.serverTrust());
        var factory = new PostQuantumTransportSecurityContextFactory(CryptoSuites.defaults());
        var material = new ClientTlsMaterial(pki.clientKeys(), PASSWORD, "PKCS12", pki.clientTrust(), PASSWORD, "PKCS12",
                Set.of("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="));

        assertThatThrownBy(() -> serveOnce(server, port -> {
            var http = CustodianBankHostToHostClient.buildHttpClient(material, factory, Duration.ofSeconds(5));
            http.send(HttpRequest.newBuilder(URI.create("https://localhost:" + port + "/ping"))
                    .version(java.net.http.HttpClient.Version.HTTP_1_1).timeout(Duration.ofSeconds(10)).build(),
                    HttpResponse.BodyHandlers.ofString());
        })).isInstanceOf(java.io.IOException.class);
    }

    @Test
    void refusesToFallBackToTheJdkDefaultTrustStore() {
        var factory = new PostQuantumTransportSecurityContextFactory(CryptoSuites.defaults());
        var material = new ClientTlsMaterial(null, null, null, null, null, null, Set.of());
        assertThatThrownBy(() -> factory.clientContext(material))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("explicit trust store");
    }

    interface Call { void run(int port) throws Exception; }

    /** Serves one HTTP/1.1 request on a BCJSSE server socket; returns the client certificate subject it saw. */
    private static String serveOnce(SSLContext server, Call call) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (SSLServerSocket ss = (SSLServerSocket) server.getServerSocketFactory()
                .createServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Future<String> served = pool.submit(() -> {
                try (SSLSocket s = (SSLSocket) ss.accept()) {
                    s.setSoTimeout(10_000);
                    s.startHandshake();
                    var in = s.getInputStream();
                    var head = new StringBuilder();
                    while (!head.toString().endsWith("\r\n\r\n")) {
                        int b = in.read();
                        if (b < 0) break;
                        head.append((char) b);
                    }
                    OutputStream out = s.getOutputStream();
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                            .getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    return ((X509Certificate) s.getSession().getPeerCertificates()[0]).getSubjectX500Principal().getName();
                }
            });
            try {
                call.run(ss.getLocalPort());
            } catch (Exception e) {
                served.cancel(true);
                throw e;
            }
            return served.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    private static KeyPair ec() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(256);
        return g.generateKeyPair();
    }

    private static KeyStore keys(KeyPair kp, X509Certificate cert) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry("key", kp.getPrivate(), PASSWORD, new java.security.cert.Certificate[] {cert});
        return ks;
    }

    private static KeyStore trust(X509Certificate cert) throws Exception {
        KeyStore ts = KeyStore.getInstance("PKCS12");
        ts.load(null, null);
        ts.setCertificateEntry("peer", cert);
        return ts;
    }

    private Path write(KeyStore ks, String name) throws Exception {
        Path p = dir.resolve(name);
        try (var out = Files.newOutputStream(p)) {
            ks.store(out, PASSWORD);
        }
        return p;
    }
}
