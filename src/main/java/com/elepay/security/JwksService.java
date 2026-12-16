package com.elepay.security;

import com.elepay.common.ApiException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.Security;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.security.AlgorithmParameters;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * JWKS caching and rollover engine (Algorithm 078).
 * Manages OIDC public keys, bounded TTL caching, anti-stampede refresh limits,
 * asynchronous key rollover, and JWT signature verification.
 *
 * <p>Algorithm-agile for the post-quantum migration. Accepted JWS algorithms:
 * <ul>
 *   <li>{@code RS256} ({@code kty=RSA}) and {@code ES256} ({@code kty=EC}, P-256): classical.</li>
 *   <li>{@code ML-DSA-44}, {@code ML-DSA-65}, {@code ML-DSA-87} ({@code kty=AKP}, raw key in {@code pub}): FIPS 204,
 *       following the IETF JOSE/COSE ML-DSA draft, so the service is ready as soon as the identity provider
 *       publishes ML-DSA keys.</li>
 * </ul>
 * A token's {@code alg} must equal the algorithm its key was registered with; a key is never used with a
 * different algorithm (no algorithm confusion, no {@code none}, no HMAC with a public key).
 */
public class JwksService {

    public static final Set<String> SUPPORTED_ALGORITHMS = Set.of("RS256", "ES256", "ML-DSA-44", "ML-DSA-65", "ML-DSA-87");

    private static final String BC = BouncyCastleProvider.PROVIDER_NAME;

    static {
        if (Security.getProvider(BC) == null) Security.addProvider(new BouncyCastleProvider());
    }

    public record JwkKey(
            String kid,
            String kty,
            String alg,
            String use,
            PublicKey publicKey,
            Instant cachedAt,
            Instant expiresAt,
            boolean activeForSigning
    ) {}

    private final ObjectMapper json;
    private final Map<String, JwkKey> keyCache = new ConcurrentHashMap<>();
    private final int maxCacheSize;
    private final Duration cacheTtl;
    private final Duration minRefreshInterval;
    private final Duration rolloverGracePeriod;
    private final long nbfClockSkewSeconds;
    private volatile Instant lastRefreshAttempt = Instant.EPOCH;

    public JwksService(ObjectMapper json) {
        this(json, 100, Duration.ofHours(1), Duration.ofSeconds(10), Duration.ofMinutes(30), 60L);
    }

    public JwksService(ObjectMapper json, int maxCacheSize, Duration cacheTtl, Duration minRefreshInterval) {
        this(json, maxCacheSize, cacheTtl, minRefreshInterval, Duration.ofMinutes(30), 60L);
    }

    public JwksService(ObjectMapper json, int maxCacheSize, Duration cacheTtl, Duration minRefreshInterval,
                       Duration rolloverGracePeriod, long nbfClockSkewSeconds) {
        this.json = json != null ? json : new ObjectMapper();
        this.maxCacheSize = maxCacheSize;
        this.cacheTtl = cacheTtl;
        this.minRefreshInterval = minRefreshInterval;
        this.rolloverGracePeriod = rolloverGracePeriod != null ? rolloverGracePeriod : Duration.ofMinutes(30);
        this.nbfClockSkewSeconds = Math.max(0L, nbfClockSkewSeconds);
    }

    public void registerKey(String kid, String alg, String use, PublicKey publicKey, boolean activeForSigning) {
        evictExpiredKeysIfFull();
        Instant now = Instant.now();
        String resolvedAlg = alg != null ? alg : "RS256";
        if (!SUPPORTED_ALGORITHMS.contains(resolvedAlg)) {
            throw ApiException.badRequest("unsupported_jwk_alg", "Unsupported JWS algorithm: " + resolvedAlg);
        }
        JwkKey key = new JwkKey(kid, ktyFor(resolvedAlg), resolvedAlg, use != null ? use : "sig", publicKey, now, now.plus(cacheTtl), activeForSigning);
        keyCache.put(kid, key);
    }

    /**
     * Registers a locally held verification key (ELEPAY-native token keys) that never expires from the cache and
     * is never evicted to make room for fetched keys. The key stays bound to {@code alg}.
     */
    public void registerPinnedKey(String kid, String alg, PublicKey publicKey, boolean activeForSigning) {
        if (kid == null || kid.isBlank() || publicKey == null) {
            throw new IllegalArgumentException("A pinned JWK needs a kid and a public key");
        }
        if (!SUPPORTED_ALGORITHMS.contains(alg)) {
            throw ApiException.badRequest("unsupported_jwk_alg", "Unsupported JWS algorithm: " + alg);
        }
        JwkKey existing = keyCache.get(kid);
        if (existing != null && !existing.publicKey().equals(publicKey)) {
            throw new IllegalStateException("Two different keys share the kid " + kid);
        }
        keyCache.put(kid, new JwkKey(kid, ktyFor(alg), alg, "sig", publicKey, Instant.now(), Instant.MAX, activeForSigning));
    }

    /** The public JWK Set ({@code {"keys":[...]}}) of every unexpired key, for publication. No private material. */
    public Map<String, Object> publicJwks() {
        java.util.List<Map<String, Object>> keys = new java.util.ArrayList<>();
        Instant now = Instant.now();
        keyCache.values().stream()
                .filter(k -> !now.isAfter(k.expiresAt()))
                .sorted(java.util.Comparator.comparing((JwkKey k) -> !k.activeForSigning()).thenComparing(JwkKey::kid))
                .forEach(k -> {
                    Map<String, Object> jwk = new java.util.LinkedHashMap<>(publicJwkMembers(k));
                    jwk.put("kid", k.kid());
                    jwk.put("alg", k.alg());
                    jwk.put("use", k.use());
                    keys.add(jwk);
                });
        return Map.of("keys", java.util.List.copyOf(keys));
    }

    private static Map<String, Object> publicJwkMembers(JwkKey k) {
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        switch (k.kty()) {
            case "EC" -> {
                return Es256TokenSignerFactory.ecJwk((java.security.interfaces.ECPublicKey) k.publicKey());
            }
            case "RSA" -> {
                var rsa = (java.security.interfaces.RSAPublicKey) k.publicKey();
                return Map.of("kty", "RSA", "n", b64.encodeToString(unsigned(rsa.getModulus())),
                        "e", b64.encodeToString(unsigned(rsa.getPublicExponent())));
            }
            default -> {
                byte[] raw = SubjectPublicKeyInfo.getInstance(k.publicKey().getEncoded()).getPublicKeyData().getBytes();
                return Map.of("kty", "AKP", "pub", b64.encodeToString(raw));
            }
        }
    }

    private static byte[] unsigned(BigInteger v) {
        byte[] b = v.toByteArray();
        return (b.length > 1 && b[0] == 0) ? java.util.Arrays.copyOfRange(b, 1, b.length) : b;
    }

    public void parseAndCacheJwks(String jwksJson) {
        try {
            JsonNode root = json.readTree(jwksJson);
            JsonNode keysNode = root.get("keys");
            if (keysNode == null || !keysNode.isArray()) {
                throw ApiException.badRequest("invalid_jwks", "JWKS must contain a 'keys' array");
            }
            Instant now = Instant.now();
            lastRefreshAttempt = now;

            for (JsonNode keyNode : keysNode) {
                String kty = keyNode.path("kty").asText("RSA");
                String kid = keyNode.path("kid").asText();
                String use = keyNode.path("use").asText("sig");
                String alg = keyNode.path("alg").asText(defaultAlgFor(kty));
                if (kid.isEmpty() || !SUPPORTED_ALGORITHMS.contains(alg) || !ktyFor(alg).equalsIgnoreCase(kty)) {
                    continue; // unknown or inconsistent key: ignore rather than guess
                }
                PublicKey pubKey = switch (ktyFor(alg)) {
                    case "RSA" -> constructRsaPublicKey(keyNode.path("n").asText(), keyNode.path("e").asText());
                    case "EC" -> constructP256PublicKey(keyNode.path("crv").asText(),
                            keyNode.path("x").asText(), keyNode.path("y").asText());
                    default -> constructMlDsaPublicKey(alg, keyNode.path("pub").asText());
                };
                if (pubKey != null) {
                    evictExpiredKeysIfFull();
                    keyCache.put(kid, new JwkKey(kid, ktyFor(alg), alg, use, pubKey, now, now.plus(cacheTtl), true));
                }
            }
        } catch (ApiException ae) {
            throw ae;
        } catch (Exception ex) {
            throw ApiException.badRequest("invalid_jwks", "Failed to parse JWKS: " + ex.getMessage());
        }
    }

    public Optional<JwkKey> getKey(String kid) {
        JwkKey key = keyCache.get(kid);
        if (key != null) {
            if (Instant.now().isAfter(key.expiresAt())) {
                keyCache.remove(kid);
                return Optional.empty();
            }
            return Optional.of(key);
        }
        return Optional.empty();
    }

    public boolean canRefreshKeys() {
        return Duration.between(lastRefreshAttempt, Instant.now()).compareTo(minRefreshInterval) >= 0;
    }

    public synchronized void rolloverKey(String retiredKid, String newKid, PublicKey newPublicKey) {
        rolloverKey(retiredKid, newKid, "RS256", newPublicKey);
    }

    /** Rollover that may also change algorithm, e.g. RS256 to ML-DSA-65 during the post-quantum migration. */
    public synchronized void rolloverKey(String retiredKid, String newKid, String newAlg, PublicKey newPublicKey) {
        if (!SUPPORTED_ALGORITHMS.contains(newAlg)) {
            throw ApiException.badRequest("unsupported_jwk_alg", "Unsupported JWS algorithm: " + newAlg);
        }
        Instant now = Instant.now();
        // 1. Add new key and make it primary
        keyCache.put(newKid, new JwkKey(newKid, ktyFor(newAlg), newAlg, "sig", newPublicKey, now, now.plus(cacheTtl), true));

        // 2. Mark retired key as no longer active for new signing, but keep it for verification during rollover grace period
        JwkKey oldKey = keyCache.get(retiredKid);
        if (oldKey != null) {
            keyCache.put(retiredKid, new JwkKey(oldKey.kid(), oldKey.kty(), oldKey.alg(), oldKey.use(), oldKey.publicKey(), oldKey.cachedAt(), now.plus(rolloverGracePeriod), false));
        }
    }

    public boolean verifyJwtSignature(String token, String expectedIssuer, String expectedAudience) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length != 3) {
                return false;
            }
            String headerJson = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
            String payloadJson = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
            byte[] signatureBytes = Base64.getUrlDecoder().decode(parts[2]);

            JsonNode header = json.readTree(headerJson);
            if (header.has("crit")) {
                return false; // no critical extensions are understood
            }
            String kid = header.path("kid").asText();
            if (kid.isEmpty()) {
                return false; // keys are selected only by kid, never by trial
            }
            JsonNode algNode = header.get("alg");
            if (algNode == null || !algNode.isTextual() || !SUPPORTED_ALGORITHMS.contains(algNode.asText())) {
                return false;
            }
            String alg = algNode.asText();

            Optional<JwkKey> keyOpt = getKey(kid);
            if (keyOpt.isEmpty() || !alg.equals(keyOpt.get().alg())) {
                return false; // key is bound to one algorithm
            }

            // Verify claims
            JsonNode payload = json.readTree(payloadJson);
            if (expectedIssuer != null && !expectedIssuer.equals(payload.path("iss").asText())) {
                return false;
            }
            if (expectedAudience != null) {
                JsonNode audNode = payload.get("aud");
                boolean audMatched = false;
                if (audNode != null) {
                    if (audNode.isTextual()) {
                        audMatched = expectedAudience.equals(audNode.asText());
                    } else if (audNode.isArray()) {
                        for (JsonNode item : audNode) {
                            if (item.isTextual() && expectedAudience.equals(item.asText())) {
                                audMatched = true;
                                break;
                            }
                        }
                    }
                }
                if (!audMatched) {
                    return false;
                }
            }
            if (!payload.has("exp") || !payload.get("exp").canConvertToLong()) {
                return false;
            }
            long exp = payload.get("exp").asLong();
            if (exp <= 0 || Instant.ofEpochSecond(exp).isBefore(Instant.now())) {
                return false; // Missing or expired
            }
            if (payload.has("nbf") && !payload.get("nbf").isNull()) {
                if (!payload.get("nbf").canConvertToLong()) {
                    return false;
                }
                long nbf = payload.get("nbf").asLong();
                if (Instant.ofEpochSecond(nbf).isAfter(Instant.now().plusSeconds(nbfClockSkewSeconds))) {
                    return false; // Not yet valid beyond configured skew
                }
            }

            Signature verifier = switch (alg) {
                case "RS256" -> Signature.getInstance("SHA256withRSA");
                case "ES256" -> Signature.getInstance("SHA256withECDSAinP1363Format"); // JWS uses raw R||S
                default -> Signature.getInstance("ML-DSA", BC);
            };
            verifier.initVerify(keyOpt.get().publicKey());
            byte[] signedContent = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII);
            verifier.update(signedContent);
            return verifier.verify(signatureBytes);
        } catch (Exception e) {
            return false;
        }
    }

    static String ktyFor(String alg) {
        return alg.startsWith("ML-DSA-") ? "AKP" : alg.startsWith("ES") ? "EC" : "RSA";
    }

    private static String defaultAlgFor(String kty) {
        return "EC".equalsIgnoreCase(kty) ? "ES256" : "RSA".equalsIgnoreCase(kty) ? "RS256" : "";
    }

    private PublicKey constructP256PublicKey(String crv, String x, String y) throws Exception {
        if (!"P-256".equals(crv) || x.isEmpty() || y.isEmpty()) return null;
        AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
        params.init(new ECGenParameterSpec("secp256r1"));
        ECParameterSpec spec = params.getParameterSpec(ECParameterSpec.class);
        ECPoint point = new ECPoint(new BigInteger(1, Base64.getUrlDecoder().decode(x)),
                new BigInteger(1, Base64.getUrlDecoder().decode(y)));
        return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(point, spec));
    }

    private PublicKey constructMlDsaPublicKey(String alg, String base64UrlPub) throws Exception {
        if (base64UrlPub.isEmpty()) return null;
        ASN1ObjectIdentifier oid = switch (alg) {
            case "ML-DSA-44" -> NISTObjectIdentifiers.id_ml_dsa_44;
            case "ML-DSA-65" -> NISTObjectIdentifiers.id_ml_dsa_65;
            default -> NISTObjectIdentifiers.id_ml_dsa_87;
        };
        byte[] spki = new SubjectPublicKeyInfo(new AlgorithmIdentifier(oid),
                Base64.getUrlDecoder().decode(base64UrlPub)).getEncoded();
        return KeyFactory.getInstance("ML-DSA", BC).generatePublic(new X509EncodedKeySpec(spki));
    }

    private PublicKey constructRsaPublicKey(String base64UrlModulus, String base64UrlExponent) throws Exception {
        if (base64UrlModulus.isEmpty() || base64UrlExponent.isEmpty()) return null;
        byte[] modBytes = Base64.getUrlDecoder().decode(base64UrlModulus);
        byte[] expBytes = Base64.getUrlDecoder().decode(base64UrlExponent);
        BigInteger modulus = new BigInteger(1, modBytes);
        BigInteger exponent = new BigInteger(1, expBytes);
        RSAPublicKeySpec spec = new RSAPublicKeySpec(modulus, exponent);
        return KeyFactory.getInstance("RSA").generatePublic(spec);
    }

    private void evictExpiredKeysIfFull() {
        if (keyCache.size() >= maxCacheSize) {
            Instant now = Instant.now();
            keyCache.entrySet().removeIf(e -> now.isAfter(e.getValue().expiresAt()));
            if (keyCache.size() >= maxCacheSize) {
                // If still full, remove the oldest fetched entry; pinned local keys are never evicted.
                keyCache.values().stream()
                        .filter(k -> !Instant.MAX.equals(k.expiresAt()))
                        .min(java.util.Comparator.comparing(JwkKey::cachedAt))
                        .ifPresent(k -> keyCache.remove(k.kid()));
            }
        }
    }
}
