package com.elepay.security.pqc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.Socket;
import java.security.*;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Date;
import java.util.List;
import java.util.concurrent.*;
import javax.net.ssl.*;
import org.bouncycastle.asn1.*;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.*;
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers;
import org.junit.jupiter.api.Test;

/** Real local TLS 1.3 handshakes over loopback, BCJSSE on both sides. */
class PostQuantumTlsContextFactoryTest {
    private static final char[] PASSWORD = "test-only".toCharArray();
    private static final Identity SERVER = Identity.create("localhost");
    private static final Identity CLIENT = Identity.create("elepay-client");

    record Identity(KeyStore keyStore, KeyStore trustStore) {
        static Identity create(String cn) {
            try {
                KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
                g.initialize(256);
                KeyPair kp = g.generateKeyPair();
                X509Certificate cert = selfSigned(cn, kp);
                KeyStore ks = KeyStore.getInstance("PKCS12");
                ks.load(null, null);
                ks.setKeyEntry("key", kp.getPrivate(), PASSWORD, new java.security.cert.Certificate[] {cert});
                KeyStore ts = KeyStore.getInstance("PKCS12");
                ts.load(null, null);
                ts.setCertificateEntry("peer", cert);
                return new Identity(ks, ts);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** A self-signed ECDSA P-256 certificate with a DNS SAN, built with BouncyCastle's ASN.1 classes. */
    static X509Certificate selfSigned(String cn, KeyPair kp) throws Exception {
        AlgorithmIdentifier sigAlg = new AlgorithmIdentifier(X9ObjectIdentifiers.ecdsa_with_SHA256);
        X500Name name = new X500Name("CN=" + cn);
        long now = System.currentTimeMillis();
        V3TBSCertificateGenerator g = new V3TBSCertificateGenerator();
        g.setSerialNumber(new ASN1Integer(BigInteger.valueOf(now)));
        g.setSignature(sigAlg);
        g.setIssuer(name);
        g.setSubject(name);
        g.setStartDate(new Time(new Date(now - 60_000)));
        g.setEndDate(new Time(new Date(now + 86_400_000)));
        g.setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(kp.getPublic().getEncoded()));
        g.setExtensions(new Extensions(new Extension[] {
                new Extension(Extension.subjectAlternativeName, false,
                        new DEROctetString(new GeneralNames(new GeneralName(GeneralName.dNSName, cn)))),
                new Extension(Extension.keyUsage, true, new DEROctetString(new KeyUsage(KeyUsage.digitalSignature)))}));
        TBSCertificate tbs = g.generateTBSCertificate();
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(kp.getPrivate());
        s.update(tbs.getEncoded(ASN1Encoding.DER));
        ASN1EncodableVector v = new ASN1EncodableVector();
        v.add(tbs);
        v.add(sigAlg);
        v.add(new DERBitString(s.sign()));
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(new DERSequence(v).getEncoded(ASN1Encoding.DER)));
    }

    record Result(String protocol, String cipherSuite, String serverSawClient) {}

    private static Result handshake(SSLContext server, SSLContext client) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (SSLServerSocket ss = (SSLServerSocket) server.getServerSocketFactory()
                .createServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Future<String> accepted = pool.submit(() -> {
                try (SSLSocket s = (SSLSocket) ss.accept()) {
                    s.setSoTimeout(10_000);
                    s.startHandshake();
                    int b = s.getInputStream().read();
                    s.getOutputStream().write(b + 1);
                    s.getOutputStream().flush();
                    var peer = s.getSession().getPeerCertificates();
                    return ((X509Certificate) peer[0]).getSubjectX500Principal().getName();
                } catch (SSLPeerUnverifiedException none) {
                    return "";
                }
            });
            Socket plain = new Socket(InetAddress.getLoopbackAddress(), ss.getLocalPort());
            try (SSLSocket c = (SSLSocket) client.getSocketFactory().createSocket(plain, "localhost", ss.getLocalPort(), true)) {
                c.setSoTimeout(10_000);
                c.startHandshake();
                c.getOutputStream().write(41);
                c.getOutputStream().flush();
                assertThat(c.getInputStream().read()).isEqualTo(42);
                Result r = new Result(c.getSession().getProtocol(), c.getSession().getCipherSuite(),
                        accepted.get(15, TimeUnit.SECONDS));
                return r;
            } catch (IOException e) {
                accepted.cancel(true);
                throw e;
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void negotiatesTls13WithTheHybridGroupWhenTheServerOffersOnlyX25519MLKEM768() throws Exception {
        // The server accepts nothing but X25519MLKEM768, so a completed handshake proves the hybrid group was used:
        // BCJSSE 1.87 does not expose the negotiated group through its API.
        SSLContext server = new PostQuantumTlsContextFactory(List.of("X25519MLKEM768"), false)
                .create(SERVER.keyStore(), PASSWORD, CLIENT.trustStore());
        SSLContext client = new PostQuantumTlsContextFactory().create(null, null, SERVER.trustStore());

        Result r = handshake(server, client);

        assertThat(r.protocol()).isEqualTo("TLSv1.3");
        assertThat(r.cipherSuite()).startsWith("TLS_");
    }

    @Test
    void hybridOnlyOnBothSidesSucceeds() throws Exception {
        var hybridOnly = new PostQuantumTlsContextFactory(List.of("X25519MLKEM768"), false);
        Result r = handshake(hybridOnly.create(SERVER.keyStore(), PASSWORD, CLIENT.trustStore()),
                hybridOnly.create(null, null, SERVER.trustStore()));
        assertThat(r.protocol()).isEqualTo("TLSv1.3");
    }

    @Test
    void aClassicalOnlyClientCannotConnectToAHybridOnlyServer() throws Exception {
        SSLContext server = new PostQuantumTlsContextFactory(List.of("X25519MLKEM768"), false)
                .create(SERVER.keyStore(), PASSWORD, CLIENT.trustStore());
        // Plain BCJSSE client restricted to X25519, the way a not-yet-PQ peer behaves.
        SSLContext classical = SSLContext.getInstance("TLSv1.3",
                new org.bouncycastle.jsse.provider.BouncyCastleJsseProvider(false, PqcKeys.BC));
        TrustManagerFactory tmf = TrustManagerFactory.getInstance("PKIX");
        tmf.init(SERVER.trustStore());
        classical.init(null, tmf.getTrustManagers(), new SecureRandom());
        SSLContext restricted = new SSLContext(new DelegatingSpi(classical, List.of("X25519")),
                classical.getProvider(), "TLSv1.3") {};

        assertThatThrownBy(() -> handshake(server, restricted)).isInstanceOf(IOException.class);
        // Control: the same client connects once the server allows the X25519 fallback, so the failure above is the
        // key-exchange group and nothing else.
        SSLContext withFallback = new PostQuantumTlsContextFactory().create(SERVER.keyStore(), PASSWORD,
                CLIENT.trustStore());
        assertThat(handshake(withFallback, restricted).protocol()).isEqualTo("TLSv1.3");
    }

    @Test
    void mutualTlsPresentsAndVerifiesTheClientCertificate() throws Exception {
        SSLContext server = new PostQuantumTlsContextFactory(List.of("X25519MLKEM768", "X25519"), true)
                .create(SERVER.keyStore(), PASSWORD, CLIENT.trustStore());
        SSLContext client = new PostQuantumTlsContextFactory()
                .create(CLIENT.keyStore(), PASSWORD, SERVER.trustStore());

        Result r = handshake(server, client);

        assertThat(r.serverSawClient()).isEqualTo("CN=elepay-client");
    }

    @Test
    void mutualTlsRejectsAClientWithoutACertificate() throws Exception {
        SSLContext server = new PostQuantumTlsContextFactory(List.of("X25519MLKEM768"), true)
                .create(SERVER.keyStore(), PASSWORD, CLIENT.trustStore());
        SSLContext client = new PostQuantumTlsContextFactory().create(null, null, SERVER.trustStore());

        assertThatThrownBy(() -> handshake(server, client)).isInstanceOf(Exception.class);
    }

    @Test
    void theClientVerifiesTheServerAgainstTheExplicitTrustStoreOnly() throws Exception {
        SSLContext server = new PostQuantumTlsContextFactory().create(SERVER.keyStore(), PASSWORD, CLIENT.trustStore());
        SSLContext client = new PostQuantumTlsContextFactory().create(null, null, CLIENT.trustStore());

        assertThatThrownBy(() -> handshake(server, client)).isInstanceOf(IOException.class);
    }

    @Test
    void defaultParametersAreTls13WithTheHybridGroupFirst() throws Exception {
        SSLContext ctx = new PostQuantumTlsContextFactory().create(null, null, SERVER.trustStore());
        SSLParameters p = ctx.getDefaultSSLParameters();
        assertThat(p.getProtocols()).containsExactly("TLSv1.3");
        assertThat(p.getNamedGroups()).containsExactly("X25519MLKEM768", "X25519");
        SSLEngine engine = ctx.createSSLEngine("localhost", 443);
        assertThat(engine.getSSLParameters().getProtocols()).containsExactly("TLSv1.3");
        assertThat(engine.getSSLParameters().getNamedGroups()).containsExactly("X25519MLKEM768", "X25519");
    }

    @Test
    void configurationMustIncludeAHybridGroupAndNoUnknownOnes() {
        assertThatThrownBy(() -> new PostQuantumTlsContextFactory(List.of("X25519"), false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("hybrid");
        assertThatThrownBy(() -> new PostQuantumTlsContextFactory(List.of("X25519MLKEM768", "ffdhe2048"), false))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new PostQuantumTlsContextFactory(List.of(), false))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new PostQuantumTlsContextFactory().create(null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** Applies a named-group list to client sockets of a plain BCJSSE context. */
    private static final class DelegatingSpi extends SSLContextSpi {
        private final SSLContext d;
        private final List<String> groups;

        DelegatingSpi(SSLContext d, List<String> groups) {
            this.d = d;
            this.groups = groups;
        }

        private SSLParameters params() {
            SSLParameters p = new SSLParameters();
            p.setProtocols(new String[] {"TLSv1.3"});
            p.setNamedGroups(groups.toArray(String[]::new));
            return p;
        }

        @Override protected void engineInit(KeyManager[] k, TrustManager[] t, SecureRandom r) {}
        @Override protected SSLSocketFactory engineGetSocketFactory() {
            SSLSocketFactory f = d.getSocketFactory();
            return new SSLSocketFactory() {
                @Override public String[] getDefaultCipherSuites() { return f.getDefaultCipherSuites(); }
                @Override public String[] getSupportedCipherSuites() { return f.getSupportedCipherSuites(); }
                @Override public Socket createSocket(Socket s, String h, int p, boolean a) throws IOException {
                    SSLSocket out = (SSLSocket) f.createSocket(s, h, p, a);
                    out.setSSLParameters(params());
                    return out;
                }
                @Override public Socket createSocket(String h, int p) { throw new UnsupportedOperationException(); }
                @Override public Socket createSocket(String h, int p, InetAddress l, int lp) { throw new UnsupportedOperationException(); }
                @Override public Socket createSocket(InetAddress h, int p) { throw new UnsupportedOperationException(); }
                @Override public Socket createSocket(InetAddress h, int p, InetAddress l, int lp) { throw new UnsupportedOperationException(); }
            };
        }
        @Override protected SSLServerSocketFactory engineGetServerSocketFactory() { return d.getServerSocketFactory(); }
        @Override protected SSLEngine engineCreateSSLEngine() { return d.createSSLEngine(); }
        @Override protected SSLEngine engineCreateSSLEngine(String h, int p) { return d.createSSLEngine(h, p); }
        @Override protected SSLSessionContext engineGetServerSessionContext() { return d.getServerSessionContext(); }
        @Override protected SSLSessionContext engineGetClientSessionContext() { return d.getClientSessionContext(); }
    }
}
