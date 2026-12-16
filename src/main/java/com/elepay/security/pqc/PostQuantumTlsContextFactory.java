package com.elepay.security.pqc;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.Provider;
import java.security.SecureRandom;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import javax.net.ssl.*;
import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider;

/**
 * Builds {@link SSLContext}s for app-originated TLS (outbound calls to banks and rails, internal mTLS) that negotiate
 * the hybrid post-quantum key exchange X25519MLKEM768.
 *
 * <p>The JDK's own SunJSSE (JDK 25) has no hybrid post-quantum groups, so this uses BouncyCastle JSSE (BCJSSE) with
 * BouncyCastle as its crypto provider. The provider is used per context and is not installed globally, so the rest of
 * the application keeps SunJSSE. Every socket and engine from the context is TLS 1.3 only and offers the configured
 * named groups in order: by default X25519MLKEM768, then plain X25519 as a fallback for peers that are not ready.
 * Removing X25519 from the list makes post-quantum key exchange mandatory.
 *
 * <p>Client sockets from {@link SSLContext#getSocketFactory()} verify the server's host name (endpoint identification
 * {@code HTTPS}). Engines get protocols and groups; callers such as the JDK HttpClient set endpoint identification
 * themselves. Edge TLS terminates in nginx, which already offers X25519MLKEM768; this class is not used there.
 */
public final class PostQuantumTlsContextFactory {
    public static final String PROTOCOL = "TLSv1.3";
    public static final List<String> DEFAULT_NAMED_GROUPS = List.of("X25519MLKEM768", "X25519");
    /** Groups BCJSSE 1.87 implements that we accept in configuration. Hybrid ones first. */
    static final Set<String> HYBRID_GROUPS = Set.of("X25519MLKEM768", "SecP256r1MLKEM768", "SecP384r1MLKEM1024");
    static final Set<String> CLASSICAL_GROUPS = Set.of("X25519", "x25519", "secp256r1", "secp384r1", "x448");

    private final List<String> namedGroups;
    private final boolean requireClientCertificates;

    /** Default groups, no client certificates required of peers. */
    public PostQuantumTlsContextFactory() {
        this(DEFAULT_NAMED_GROUPS, false);
    }

    /**
     * @param namedGroups key-exchange groups in preference order; must contain at least one hybrid PQ group
     * @param requireClientCertificates whether server sockets made from the context demand a client certificate (mTLS)
     */
    public PostQuantumTlsContextFactory(List<String> namedGroups, boolean requireClientCertificates) {
        this.namedGroups = validateNamedGroups(namedGroups);
        this.requireClientCertificates = requireClientCertificates;
    }

    public List<String> namedGroups() { return namedGroups; }

    /**
     * Creates an initialised TLS 1.3 context.
     *
     * @param keyStore    our certificate and private key (server identity, or client identity for mTLS); null for a
     *                    client that presents no certificate
     * @param keyPassword password of the private key entries; may be null when {@code keyStore} is null
     * @param trustStore  the explicit trust anchors for the peer; required, the JDK default trust store is never used
     */
    public SSLContext create(KeyStore keyStore, char[] keyPassword, KeyStore trustStore) throws GeneralSecurityException {
        return create(keyStore, keyPassword, trustStore, UnaryOperator.identity());
    }

    /**
     * As {@link #create(KeyStore, char[], KeyStore)}, with {@code trustDecorator} wrapping the PKIX trust manager, for
     * example to add SPKI pinning on top of normal chain validation. The decorator must call the wrapped manager.
     */
    public SSLContext create(KeyStore keyStore, char[] keyPassword, KeyStore trustStore,
                             UnaryOperator<X509ExtendedTrustManager> trustDecorator) throws GeneralSecurityException {
        if (trustStore == null) throw new IllegalArgumentException("An explicit trust store is required");
        Provider jsse = new BouncyCastleJsseProvider(false, PqcKeys.BC);
        KeyManager[] keyManagers = null;
        if (keyStore != null) {
            KeyManagerFactory kmf = KeyManagerFactory.getInstance("PKIX", jsse);
            kmf.init(keyStore, keyPassword);
            keyManagers = kmf.getKeyManagers();
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance("PKIX", jsse);
        tmf.init(trustStore);
        TrustManager[] trustManagers = tmf.getTrustManagers();
        for (int i = 0; i < trustManagers.length; i++) {
            if (trustManagers[i] instanceof X509ExtendedTrustManager x) trustManagers[i] = trustDecorator.apply(x);
        }
        SSLContext delegate = SSLContext.getInstance(PROTOCOL, jsse);
        delegate.init(keyManagers, trustManagers, new SecureRandom());
        return new ConfiguredContext(new ConfiguredSpi(delegate), jsse);
    }

    /** The parameters applied to every socket and engine: TLS 1.3, the named groups, optional mTLS for servers. */
    public SSLParameters parameters(boolean clientSocket, boolean serverSocket) {
        SSLParameters p = new SSLParameters();
        p.setProtocols(new String[] {PROTOCOL});
        p.setNamedGroups(namedGroups.toArray(String[]::new));
        if (clientSocket) p.setEndpointIdentificationAlgorithm("HTTPS");
        if (serverSocket && requireClientCertificates) p.setNeedClientAuth(true);
        return p;
    }

    static List<String> validateNamedGroups(List<String> groups) {
        if (groups == null || groups.isEmpty()) throw new IllegalStateException("No TLS named groups configured");
        boolean hybrid = false;
        for (String g : groups) {
            if (HYBRID_GROUPS.contains(g)) {
                hybrid = true;
            } else if (!CLASSICAL_GROUPS.contains(g)) {
                throw new IllegalStateException("Unsupported TLS named group " + g + "; use X25519MLKEM768, "
                        + "SecP256r1MLKEM768, SecP384r1MLKEM1024, X25519, secp256r1, secp384r1 or x448");
            }
        }
        if (!hybrid) throw new IllegalStateException("The TLS named groups must include a hybrid post-quantum group");
        return List.copyOf(groups);
    }

    private Socket client(Socket s) {
        if (s instanceof SSLSocket ssl) ssl.setSSLParameters(parameters(true, false));
        return s;
    }

    private ServerSocket server(ServerSocket s) {
        if (s instanceof SSLServerSocket ssl) ssl.setSSLParameters(parameters(false, true));
        return s;
    }

    private SSLEngine engine(SSLEngine e) {
        e.setSSLParameters(parameters(false, requireClientCertificates));
        return e;
    }

    private static final class ConfiguredContext extends SSLContext {
        ConfiguredContext(SSLContextSpi spi, Provider provider) {
            super(spi, provider, PROTOCOL);
        }
    }

    /** Delegates to the BCJSSE context and applies {@link #parameters} to everything it creates. */
    private final class ConfiguredSpi extends SSLContextSpi {
        private final SSLContext delegate;

        ConfiguredSpi(SSLContext delegate) {
            this.delegate = delegate;
        }

        @Override
        protected void engineInit(KeyManager[] km, TrustManager[] tm, SecureRandom sr) {
            throw new IllegalStateException("Already initialised by PostQuantumTlsContextFactory");
        }

        @Override
        protected SSLSocketFactory engineGetSocketFactory() {
            return new ClientFactory(delegate.getSocketFactory());
        }

        @Override
        protected SSLServerSocketFactory engineGetServerSocketFactory() {
            return new ServerFactory(delegate.getServerSocketFactory());
        }

        @Override
        protected SSLEngine engineCreateSSLEngine() {
            return engine(delegate.createSSLEngine());
        }

        @Override
        protected SSLEngine engineCreateSSLEngine(String host, int port) {
            return engine(delegate.createSSLEngine(host, port));
        }

        @Override
        protected SSLSessionContext engineGetServerSessionContext() {
            return delegate.getServerSessionContext();
        }

        @Override
        protected SSLSessionContext engineGetClientSessionContext() {
            return delegate.getClientSessionContext();
        }

        @Override
        protected SSLParameters engineGetDefaultSSLParameters() {
            return parameters(false, false);
        }

        @Override
        protected SSLParameters engineGetSupportedSSLParameters() {
            return delegate.getSupportedSSLParameters();
        }
    }

    private final class ClientFactory extends SSLSocketFactory {
        private final SSLSocketFactory d;

        ClientFactory(SSLSocketFactory d) {
            this.d = d;
        }

        @Override public String[] getDefaultCipherSuites() { return d.getDefaultCipherSuites(); }
        @Override public String[] getSupportedCipherSuites() { return d.getSupportedCipherSuites(); }
        @Override public Socket createSocket() throws IOException { return client(d.createSocket()); }
        @Override public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
            return client(d.createSocket(s, host, port, autoClose));
        }
        @Override public Socket createSocket(Socket s, InputStream consumed, boolean autoClose) throws IOException {
            return client(d.createSocket(s, consumed, autoClose));
        }
        @Override public Socket createSocket(String host, int port) throws IOException {
            return client(d.createSocket(host, port));
        }
        @Override public Socket createSocket(String host, int port, InetAddress local, int localPort) throws IOException {
            return client(d.createSocket(host, port, local, localPort));
        }
        @Override public Socket createSocket(InetAddress host, int port) throws IOException {
            return client(d.createSocket(host, port));
        }
        @Override public Socket createSocket(InetAddress host, int port, InetAddress local, int localPort) throws IOException {
            return client(d.createSocket(host, port, local, localPort));
        }
    }

    private final class ServerFactory extends SSLServerSocketFactory {
        private final SSLServerSocketFactory d;

        ServerFactory(SSLServerSocketFactory d) {
            this.d = d;
        }

        @Override public String[] getDefaultCipherSuites() { return d.getDefaultCipherSuites(); }
        @Override public String[] getSupportedCipherSuites() { return d.getSupportedCipherSuites(); }
        @Override public ServerSocket createServerSocket() throws IOException { return server(d.createServerSocket()); }
        @Override public ServerSocket createServerSocket(int port) throws IOException {
            return server(d.createServerSocket(port));
        }
        @Override public ServerSocket createServerSocket(int port, int backlog) throws IOException {
            return server(d.createServerSocket(port, backlog));
        }
        @Override public ServerSocket createServerSocket(int port, int backlog, InetAddress bind) throws IOException {
            return server(d.createServerSocket(port, backlog, bind));
        }
    }
}
