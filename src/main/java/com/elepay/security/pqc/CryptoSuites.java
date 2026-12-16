package com.elepay.security.pqc;

import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The algorithm registry: which suites new data is protected with, and which suites are retired.
 *
 * <ul>
 *   <li>{@code elepay.crypto.signature-suite}: suite for new signatures (default {@code HYBRID_MLDSA65_ED25519}).</li>
 *   <li>{@code elepay.crypto.kem-suite}: suite for new sealed envelopes (default {@code HYBRID_X25519_MLKEM768}).</li>
 *   <li>{@code elepay.crypto.tls.named-groups}: TLS 1.3 key-exchange groups for app-originated TLS, in preference
 *       order (default {@code X25519MLKEM768,X25519}).</li>
 *   <li>{@code elepay.crypto.denied-suites}: comma-separated suite ids that may no longer be used, not even to verify
 *       or open existing data. Use it to retire a suite once its data has been re-protected.</li>
 * </ul>
 *
 * <p>The configured suites only choose what <em>new</em> data uses. Verification and opening read the suite id from
 * the data itself and consult only the deny-list, so changing the configured suite never breaks stored data.
 */
@Component
public class CryptoSuites {
    public static final String DEFAULT_SIGNATURE_SUITE = "HYBRID_MLDSA65_ED25519";
    public static final String DEFAULT_KEM_SUITE = "HYBRID_X25519_MLKEM768";
    public static final String DEFAULT_TLS_NAMED_GROUPS = "X25519MLKEM768,X25519";

    private final SignatureSuite signatureSuite;
    private final KemSuite kemSuite;
    private final List<String> tlsNamedGroups;
    private final Set<String> denied;

    public CryptoSuites(@Value("${elepay.crypto.signature-suite:" + DEFAULT_SIGNATURE_SUITE + "}") String signatureSuite,
                        @Value("${elepay.crypto.kem-suite:" + DEFAULT_KEM_SUITE + "}") String kemSuite,
                        @Value("${elepay.crypto.tls.named-groups:" + DEFAULT_TLS_NAMED_GROUPS + "}") String tlsNamedGroups,
                        @Value("${elepay.crypto.denied-suites:}") String deniedSuites) {
        this.denied = parseDenied(deniedSuites);
        this.signatureSuite = parse(signatureSuite, DEFAULT_SIGNATURE_SUITE, SignatureSuite::fromId,
                "elepay.crypto.signature-suite");
        this.kemSuite = parse(kemSuite, DEFAULT_KEM_SUITE, KemSuite::fromId, "elepay.crypto.kem-suite");
        this.tlsNamedGroups = PostQuantumTlsContextFactory.validateNamedGroups(split(
                tlsNamedGroups == null || tlsNamedGroups.isBlank() ? DEFAULT_TLS_NAMED_GROUPS : tlsNamedGroups));
        if (denied.contains(this.signatureSuite.id())) {
            throw new IllegalStateException("elepay.crypto.signature-suite " + this.signatureSuite.id() + " is denied");
        }
        if (denied.contains(this.kemSuite.id())) {
            throw new IllegalStateException("elepay.crypto.kem-suite " + this.kemSuite.id() + " is denied");
        }
    }

    /** The defaults, with nothing denied: for tests, tools and code constructed outside Spring. */
    public static CryptoSuites defaults() {
        return new CryptoSuites(DEFAULT_SIGNATURE_SUITE, DEFAULT_KEM_SUITE, DEFAULT_TLS_NAMED_GROUPS, "");
    }

    public SignatureSuite signatureSuite() { return signatureSuite; }

    public KemSuite kemSuite() { return kemSuite; }

    public List<String> tlsNamedGroups() { return tlsNamedGroups; }

    public Set<String> deniedSuites() { return denied; }

    /** Whether data protected with this suite id may still be verified or opened. Unknown ids are not allowed. */
    public boolean allowed(String suiteId) {
        if (suiteId == null || denied.contains(suiteId)) return false;
        try {
            SignatureSuite.fromId(suiteId);
            return true;
        } catch (IllegalArgumentException notSignature) {
            try {
                KemSuite.fromId(suiteId);
                return true;
            } catch (IllegalArgumentException notKem) {
                return false;
            }
        }
    }

    /** A TLS context factory using the configured named groups. */
    public PostQuantumTlsContextFactory tlsContextFactory(boolean requireClientCertificates) {
        return new PostQuantumTlsContextFactory(tlsNamedGroups, requireClientCertificates);
    }

    private static <T> T parse(String configured, String fallback, java.util.function.Function<String, T> parser,
                               String property) {
        String id = configured == null || configured.isBlank() ? fallback : configured.trim();
        try {
            return parser.apply(id);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(property + " names an unknown suite: " + id, e);
        }
    }

    private static Set<String> parseDenied(String configured) {
        Set<String> out = new LinkedHashSet<>();
        for (String id : split(configured)) {
            boolean known = Arrays.stream(SignatureSuite.values()).anyMatch(s -> s.id().equals(id))
                    || Arrays.stream(KemSuite.values()).anyMatch(s -> s.id().equals(id));
            if (!known) throw new IllegalStateException("elepay.crypto.denied-suites names an unknown suite: " + id);
            out.add(id);
        }
        return Collections.unmodifiableSet(out);
    }

    private static List<String> split(String csv) {
        if (csv == null) return List.of();
        return Arrays.stream(csv.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }
}
