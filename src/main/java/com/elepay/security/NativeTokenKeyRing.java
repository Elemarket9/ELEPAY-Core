package com.elepay.security;

import com.elepay.common.RuntimeMode;
import com.elepay.identity.NativeTokenKeyRegistry;
import com.elepay.identity.NativeTokenKeys;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jwt.JWTClaimsSet;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Asymmetric signing keys for ELEPAY-native sign-in tokens (FIX 8): one current signing key and at most one
 * previous verification key, each with a {@code kid} and bound to exactly one JWS algorithm.
 *
 * <p>Keys come from {@code elepay.auth.native-token.*}: a PKCS#8 private key given inline (base64 DER or PEM) or as
 * a file path. Outside production a throwaway key is generated when none is configured; production refuses to
 * start without a configured key. Verification goes through a dedicated {@link JwksService} holding only these
 * pinned keys, which selects by {@code kid} and rejects any token whose {@code alg} differs from the key's.
 *
 * <p>Legacy HS256 native tokens are accepted only while {@link #hs256Accepted(Instant)} is true: in production that
 * requires {@code elepay.auth.native-token.hs256-accept-until} to be set to a future instant (default: closed).
 */
@Component
public class NativeTokenKeyRing implements NativeTokenKeys, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(NativeTokenKeyRing.class);

    /** Configuration as read from {@code elepay.auth.native-token.*}. Blank strings mean unset. */
    public record Settings(
            String algorithm,
            String signingKey,
            String signingKeyPath,
            String keyId,
            String previousAlgorithm,
            String previousKey,
            String previousKeyPath,
            String previousKeyId,
            String hs256AcceptUntil) {

        public static Settings from(Environment env) {
            String p = "elepay.auth.native-token.";
            return new Settings(
                    env.getProperty(p + "algorithm", Es256TokenSignerFactory.ALGORITHM),
                    env.getProperty(p + "signing-key", ""),
                    env.getProperty(p + "signing-key-path", ""),
                    env.getProperty(p + "key-id", ""),
                    env.getProperty(p + "previous-algorithm", ""),
                    env.getProperty(p + "previous-key", ""),
                    env.getProperty(p + "previous-key-path", ""),
                    env.getProperty(p + "previous-key-id", ""),
                    env.getProperty(p + "hs256-accept-until", ""));
        }

        public boolean hasSigningKey() {
            return !blank(signingKey) || !blank(signingKeyPath);
        }

        @Override
        public String toString() {
            return "NativeTokenSettings[algorithm=" + algorithm + ", redacted]";
        }
    }

    private final TokenSigner current;
    private final JwksService verificationKeys;
    private final Map<String, String> algorithmByKid;
    private final boolean ephemeral;
    private final Instant hs256AcceptUntil;
    private Environment registeredFor;

    @Autowired
    public NativeTokenKeyRing(Environment env, List<TokenSignerFactory> factories) {
        this(Settings.from(env), RuntimeMode.isProduction(env), factories);
        this.registeredFor = env;
        NativeTokenKeyRegistry.register(env, this);
    }

    public NativeTokenKeyRing(Settings settings, boolean production, List<TokenSignerFactory> factories) {
        Map<String, TokenSignerFactory> byAlg = new LinkedHashMap<>();
        for (TokenSignerFactory f : factories) {
            byAlg.putIfAbsent(f.algorithm(), f);
        }
        String alg = blank(settings.algorithm()) ? Es256TokenSignerFactory.ALGORITHM : settings.algorithm().trim();
        TokenSignerFactory factory = byAlg.get(alg);
        if (factory == null || !JwksService.SUPPORTED_ALGORITHMS.contains(alg)) {
            throw new IllegalStateException("elepay.auth.native-token.algorithm " + alg
                    + " has no asymmetric signer; available: " + byAlg.keySet());
        }

        if (settings.hasSigningKey()) {
            byte[] der = KeyMaterial.privateKeyDer(
                    KeyMaterial.read(settings.signingKey(), settings.signingKeyPath(), "elepay.auth.native-token.signing-key"),
                    "elepay.auth.native-token.signing-key");
            TokenSigner probe = factory.fromPkcs8("probe", der);
            String kid = blank(settings.keyId()) ? deriveKeyId(alg, probe.publicKey()) : settings.keyId().trim();
            this.current = factory.fromPkcs8(kid, der);
            this.ephemeral = false;
        } else if (production) {
            throw new IllegalStateException("elepay.auth.native-token.signing-key (or signing-key-path) is required in "
                    + "production: refusing to sign native sign-in tokens with a throwaway key");
        } else {
            this.current = factory.generateEphemeral("ephemeral");
            this.ephemeral = true;
            log.warn("Native sign-in tokens use a throwaway {} key (kid={}); tokens stop verifying after a restart",
                    alg, current.keyId());
        }

        this.verificationKeys = new JwksService(null);
        this.algorithmByKid = new LinkedHashMap<>();
        verificationKeys.registerPinnedKey(current.keyId(), alg, current.publicKey(), true);
        algorithmByKid.put(current.keyId(), alg);

        if (!blank(settings.previousKey()) || !blank(settings.previousKeyPath())) {
            String prevAlg = blank(settings.previousAlgorithm()) ? alg : settings.previousAlgorithm().trim();
            TokenSignerFactory prevFactory = byAlg.get(prevAlg);
            if (prevFactory == null) {
                throw new IllegalStateException("elepay.auth.native-token.previous-algorithm " + prevAlg + " is not available");
            }
            PublicKey prev = KeyMaterial.publicKey(
                    KeyMaterial.read(settings.previousKey(), settings.previousKeyPath(), "elepay.auth.native-token.previous-key"),
                    prevFactory);
            String prevKid = blank(settings.previousKeyId()) ? deriveKeyId(prevAlg, prev) : settings.previousKeyId().trim();
            if (algorithmByKid.containsKey(prevKid)) {
                throw new IllegalStateException("The previous native token key has the same kid as the current key: " + prevKid);
            }
            verificationKeys.registerPinnedKey(prevKid, prevAlg, prev, false);
            algorithmByKid.put(prevKid, prevAlg);
        }

        this.hs256AcceptUntil = parseWindow(settings.hs256AcceptUntil(), production);
    }

    static Instant parseWindow(String raw, boolean production) {
        if (blank(raw)) {
            return production ? null : Instant.MAX;
        }
        String v = raw.trim();
        if (v.equalsIgnoreCase("off") || v.equalsIgnoreCase("none") || v.equalsIgnoreCase("false")) {
            return null;
        }
        try {
            return Instant.parse(v);
        } catch (DateTimeParseException e) {
            throw new IllegalStateException("elepay.auth.native-token.hs256-accept-until must be an ISO-8601 instant "
                    + "such as 2027-01-31T00:00:00Z, or off", e);
        }
    }

    /** Signs {@code claims} with the current key: header {@code {"alg":..,"kid":..,"typ":"JWT"}}. */
    @Override
    public String mint(JWTClaimsSet claims) {
        JWSHeader header = new JWSHeader.Builder(new JWSAlgorithm(current.algorithm()))
                .keyID(current.keyId())
                .type(JOSEObjectType.JWT)
                .build();
        String signingInput = header.toBase64URL() + "." + new Payload(claims.toJSONObject()).toBase64URL();
        byte[] signature = current.sign(signingInput.getBytes(StandardCharsets.US_ASCII));
        return signingInput + "." + Base64URL.encode(signature);
    }

    public TokenSigner currentSigner() {
        return current;
    }

    /** Pinned, kid-selected, algorithm-bound verifier for native tokens. */
    public JwksService verificationKeys() {
        return verificationKeys;
    }

    @Override
    public boolean verifySignature(String token, String expectedIssuer, String expectedAudience) {
        return verificationKeys.verifyJwtSignature(token, expectedIssuer, expectedAudience);
    }

    @Override
    public boolean isNativeKeyId(String kid) {
        return kid != null && algorithmByKid.containsKey(kid);
    }

    /** The algorithm the key {@code kid} is bound to, if it is a native key. */
    @Override
    public Optional<String> algorithmFor(String kid) {
        return Optional.ofNullable(kid == null ? null : algorithmByKid.get(kid));
    }

    public Map<String, Object> publicJwks() {
        return verificationKeys.publicJwks();
    }

    public boolean ephemeral() {
        return ephemeral;
    }

    @Override
    public Optional<Instant> hs256AcceptUntil() {
        return Optional.ofNullable(hs256AcceptUntil);
    }

    /** {@code es256-} plus the first 16 base64url characters of SHA-256 over the SubjectPublicKeyInfo. */
    public static String deriveKeyId(String alg, PublicKey key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getEncoded());
            return alg.toLowerCase(Locale.ROOT) + "-"
                    + Base64.getUrlEncoder().withoutPadding().encodeToString(digest).substring(0, 16);
        } catch (Exception e) {
            throw new IllegalStateException("Could not derive a key id", e);
        }
    }

    @Override
    public void destroy() {
        NativeTokenKeyRegistry.unregister(registeredFor, this);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    /** Reads PKCS#8 / SPKI key material given inline (base64 DER or PEM) or as a file. */
    static final class KeyMaterial {
        private KeyMaterial() {}

        static byte[] read(String inline, String path, String property) {
            if (!blank(inline)) {
                return inline.trim().getBytes(StandardCharsets.US_ASCII);
            }
            try {
                return Files.readAllBytes(Path.of(path.trim()));
            } catch (IOException e) {
                throw new IllegalStateException(property + "-path cannot be read: " + path, e);
            }
        }

        static byte[] privateKeyDer(byte[] material, String property) {
            String text = asText(material);
            if (text != null && text.contains("-----BEGIN")) {
                if (text.contains("BEGIN EC PRIVATE KEY") || text.contains("BEGIN RSA PRIVATE KEY")) {
                    throw new IllegalStateException(property + " must be PKCS#8 (BEGIN PRIVATE KEY); convert with "
                            + "openssl pkcs8 -topk8 -nocrypt");
                }
                return pem(text, "PRIVATE KEY", property);
            }
            return derOrBase64(material, text, property);
        }

        static PublicKey publicKey(byte[] material, TokenSignerFactory factory) {
            String property = "elepay.auth.native-token.previous-key";
            String text = asText(material);
            if (text != null && text.contains("BEGIN PUBLIC KEY")) {
                return factory.publicKeyFromSpki(pem(text, "PUBLIC KEY", property));
            }
            byte[] der = text != null && text.contains("BEGIN PRIVATE KEY")
                    ? pem(text, "PRIVATE KEY", property)
                    : derOrBase64(material, text, property);
            try {
                return factory.publicKeyFromSpki(der);
            } catch (IllegalStateException notSpki) {
                return factory.fromPkcs8("previous", der).publicKey();
            }
        }

        private static byte[] derOrBase64(byte[] material, String text, String property) {
            if (material.length > 0 && material[0] == 0x30 && text == null) {
                return material; // binary DER file
            }
            String compact = text == null ? "" : text.replaceAll("\\s", "");
            try {
                return Base64.getDecoder().decode(compact);
            } catch (IllegalArgumentException e) {
                try {
                    return Base64.getUrlDecoder().decode(compact);
                } catch (IllegalArgumentException e2) {
                    throw new IllegalStateException(property + " must be base64 PKCS#8 DER or PEM", e2);
                }
            }
        }

        private static byte[] pem(String text, String label, String property) {
            String begin = "-----BEGIN " + label + "-----";
            String end = "-----END " + label + "-----";
            int b = text.indexOf(begin);
            int e = text.indexOf(end);
            if (b < 0 || e < b) {
                throw new IllegalStateException(property + " PEM must contain a " + label + " block");
            }
            return Base64.getMimeDecoder().decode(text.substring(b + begin.length(), e));
        }

        private static String asText(byte[] material) {
            for (byte x : material) {
                if (x < 0x09 || (x > 0x0d && x < 0x20) || x < 0) {
                    return null;
                }
            }
            return new String(material, StandardCharsets.US_ASCII);
        }
    }
}
