package com.elepay.security;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

/**
 * Builds the TLS context for an outbound, mutually authenticated link (zero trust: every internal or partner hop
 * is encrypted and both ends are authenticated).
 *
 * <p>The default implementation is {@link JdkTransportSecurityContextFactory} (JDK JSSE, TLS 1.3 only). A
 * post-quantum hybrid provider (for example X25519MLKEM768 key exchange) can replace it by registering a single
 * Spring bean of this type; callers obtain the factory through an {@code ObjectProvider} and fall back to the JDK
 * implementation when none is registered, so they need no change.
 */
public interface TransportSecurityContextFactory {

    /**
     * Key and trust material for one client link, read from files.
     *
     * @param keyStorePath    client certificate and private key (PKCS12 by default); null for server-auth-only TLS
     * @param trustStorePath  explicit trust anchors for the peer; null means the JDK default trust store
     * @param spkiSha256Pins  optional base64 SHA-256 digests of acceptable peer SubjectPublicKeyInfo; empty = no pinning
     */
    record ClientTlsMaterial(
            Path keyStorePath,
            char[] keyStorePassword,
            String keyStoreType,
            Path trustStorePath,
            char[] trustStorePassword,
            String trustStoreType,
            Set<String> spkiSha256Pins) {

        public ClientTlsMaterial {
            keyStoreType = (keyStoreType == null || keyStoreType.isBlank()) ? "PKCS12" : keyStoreType.trim();
            trustStoreType = (trustStoreType == null || trustStoreType.isBlank()) ? "PKCS12" : trustStoreType.trim();
            spkiSha256Pins = spkiSha256Pins == null ? Set.of() : Set.copyOf(spkiSha256Pins);
        }

        public boolean mutual() {
            return keyStorePath != null;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof ClientTlsMaterial m
                    && Objects.equals(keyStorePath, m.keyStorePath) && Objects.equals(trustStorePath, m.trustStorePath)
                    && Arrays.equals(keyStorePassword, m.keyStorePassword)
                    && Arrays.equals(trustStorePassword, m.trustStorePassword)
                    && keyStoreType.equals(m.keyStoreType) && trustStoreType.equals(m.trustStoreType)
                    && spkiSha256Pins.equals(m.spkiSha256Pins);
        }

        @Override
        public int hashCode() {
            return Objects.hash(keyStorePath, trustStorePath, keyStoreType, trustStoreType, spkiSha256Pins);
        }

        @Override
        public String toString() {
            return "ClientTlsMaterial[keyStore=" + keyStorePath + ", trustStore=" + trustStorePath
                    + ", pins=" + spkiSha256Pins.size() + ", passwords redacted]";
        }
    }

    /** Short name for logs, e.g. {@code jdk-tls13}. */
    String name();

    /** A client {@link SSLContext} presenting the client certificate (when given) and trusting only the trust store. */
    SSLContext clientContext(ClientTlsMaterial material);

    /** Parameters to apply on every client connection: TLS 1.3 only and HTTPS host name verification. */
    default SSLParameters clientParameters() {
        SSLParameters p = new SSLParameters();
        p.setProtocols(new String[] {"TLSv1.3"});
        p.setEndpointIdentificationAlgorithm("HTTPS");
        return p;
    }
}
