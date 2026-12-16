package com.elepay.security.pqc;

import com.elepay.security.JdkTransportSecurityContextFactory;
import com.elepay.security.TransportSecurityContextFactory;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.function.UnaryOperator;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.X509ExtendedTrustManager;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Outbound mutual TLS with hybrid post-quantum key exchange (X25519MLKEM768 first, classical X25519 fallback unless
 * removed from {@code elepay.crypto.tls.named-groups}). Registered as the {@link TransportSecurityContextFactory}, so
 * every link that asks for one (today the custodian bank host-to-host client) gets post-quantum key exchange without
 * code changes. Set {@code elepay.crypto.tls.provider=jdk} to fall back to plain JDK TLS 1.3.
 *
 * <p>Peer certificates are validated against the explicit trust store only (never the JDK default store), and the
 * configured SPKI pins, when present, are enforced on top of normal chain validation.
 */
@Component
@ConditionalOnProperty(name = "elepay.crypto.tls.provider", havingValue = "hybrid-pq", matchIfMissing = true)
public class PostQuantumTransportSecurityContextFactory implements TransportSecurityContextFactory {
    private final PostQuantumTlsContextFactory tls;

    public PostQuantumTransportSecurityContextFactory(CryptoSuites suites) {
        this.tls = new PostQuantumTlsContextFactory(suites.tlsNamedGroups(), false);
    }

    @Override
    public String name() {
        return "bcjsse-tls13-" + String.join("+", tls.namedGroups());
    }

    @Override
    public SSLContext clientContext(ClientTlsMaterial m) {
        if (m.trustStorePath() == null) {
            throw new IllegalStateException("Post-quantum TLS needs an explicit trust store for the peer: "
                    + "configure the link's trust store (the JDK default trust store is never used)");
        }
        try {
            KeyStore keyStore = m.keyStorePath() == null ? null : load(m.keyStoreType(), m.keyStorePath(), m.keyStorePassword());
            KeyStore trustStore = load(m.trustStoreType(), m.trustStorePath(), m.trustStorePassword());
            UnaryOperator<X509ExtendedTrustManager> decorator = m.spkiSha256Pins().isEmpty()
                    ? UnaryOperator.identity()
                    : base -> new JdkTransportSecurityContextFactory.PinningTrustManager(base, m.spkiSha256Pins());
            return tls.create(keyStore, m.keyStorePassword(), trustStore, decorator);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Could not build the post-quantum TLS context (" + e.getClass().getSimpleName()
                    + "): check the key store, trust store and their passwords", e);
        }
    }

    /**
     * TLS 1.3, host name verification and the hybrid named groups. Callers such as the JDK HttpClient apply these to
     * every engine, so the groups must be carried here and not only by the context.
     */
    @Override
    public SSLParameters clientParameters() {
        return tls.parameters(true, false);
    }

    private static KeyStore load(String type, Path path, char[] password) throws Exception {
        KeyStore ks = KeyStore.getInstance(type);
        try (InputStream in = Files.newInputStream(path)) {
            ks.load(in, password);
        }
        return ks;
    }
}
