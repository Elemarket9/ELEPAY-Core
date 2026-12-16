package com.elepay.security;

import java.io.InputStream;
import java.net.Socket;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.Set;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;

/** JDK JSSE {@link TransportSecurityContextFactory}: TLS 1.3 only, explicit trust store, optional SPKI pinning. */
public class JdkTransportSecurityContextFactory implements TransportSecurityContextFactory {

    @Override
    public String name() {
        return "jdk-tls13";
    }

    @Override
    public SSLContext clientContext(ClientTlsMaterial m) {
        try {
            KeyManager[] keyManagers = null;
            if (m.keyStorePath() != null) {
                KeyStore ks = load(m.keyStoreType(), m.keyStorePath(), m.keyStorePassword());
                KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                kmf.init(ks, m.keyStorePassword());
                keyManagers = kmf.getKeyManagers();
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(m.trustStorePath() == null ? null : load(m.trustStoreType(), m.trustStorePath(), m.trustStorePassword()));
            X509ExtendedTrustManager base = null;
            for (TrustManager tm : tmf.getTrustManagers()) {
                if (tm instanceof X509ExtendedTrustManager x) {
                    base = x;
                    break;
                }
            }
            if (base == null) {
                throw new IllegalStateException("No X.509 trust manager available");
            }
            TrustManager trust = m.spkiSha256Pins().isEmpty() ? base : new PinningTrustManager(base, m.spkiSha256Pins());
            SSLContext ctx = SSLContext.getInstance("TLSv1.3");
            ctx.init(keyManagers, new TrustManager[] {trust}, null);
            return ctx;
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Could not build the TLS context (" + e.getClass().getSimpleName()
                    + "): check the key store, trust store and their passwords", e);
        }
    }

    private static KeyStore load(String type, java.nio.file.Path path, char[] password) throws Exception {
        KeyStore ks = KeyStore.getInstance(type);
        try (InputStream in = Files.newInputStream(path)) {
            ks.load(in, password);
        }
        return ks;
    }

    /** base64 SHA-256 of a certificate's SubjectPublicKeyInfo (the HPKP / {@code pin-sha256} form). */
    public static String spkiSha256(X509Certificate cert) {
        try {
            return Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(cert.getPublicKey().getEncoded()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Runs normal PKIX validation and host name checks first, then requires at least one certificate of the
     * validated chain to match a configured pin (leaf or an intermediate/CA key, so a pin can survive renewals).
     */
    public static final class PinningTrustManager extends X509ExtendedTrustManager {
        private final X509ExtendedTrustManager delegate;
        private final Set<String> pins;

        public PinningTrustManager(X509ExtendedTrustManager delegate, Set<String> pins) {
            this.delegate = delegate;
            this.pins = pins;
        }

        private void pin(X509Certificate[] chain) throws CertificateException {
            if (chain != null) {
                for (X509Certificate c : chain) {
                    if (pins.contains(spkiSha256(c))) {
                        return;
                    }
                }
            }
            throw new CertificateException("Peer certificate chain matches none of the configured SPKI pins");
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            delegate.checkServerTrusted(chain, authType, socket);
            pin(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            delegate.checkServerTrusted(chain, authType, engine);
            pin(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            delegate.checkServerTrusted(chain, authType);
            pin(chain);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            delegate.checkClientTrusted(chain, authType, socket);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            delegate.checkClientTrusted(chain, authType, engine);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            delegate.checkClientTrusted(chain, authType);
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return delegate.getAcceptedIssuers();
        }
    }
}
