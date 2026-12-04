package com.elepay.identity;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * A minimal FIDO2 authenticator for tests: ES256 key, "none" attestation, signature counter. Produces the same
 * JSON a browser returns from navigator.credentials.create() / get() after base64url encoding.
 */
public final class SoftwareAuthenticator {
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getUrlDecoder();
    private static final ObjectMapper JSON = new ObjectMapper();

    private final KeyPair keyPair;
    private final byte[] credentialId = new byte[32];
    private final String origin;
    private int counter;

    public SoftwareAuthenticator(String origin) {
        this.origin = origin;
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            this.keyPair = g.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        new SecureRandom().nextBytes(credentialId);
    }

    /** Answers navigator.credentials.create({publicKey}) for the given options JSON. */
    public String register(String createOptionsJson) {
        JsonNode pk = publicKey(createOptionsJson);
        String rpId = pk.get("rp").get("id").asString();
        byte[] clientData = clientData("webauthn.create", pk.get("challenge").asString());
        ByteArrayOutputStream auth = new ByteArrayOutputStream();
        auth.writeBytes(sha256(rpId.getBytes(StandardCharsets.UTF_8)));
        auth.write(0x41 | 0x04); // UP | UV | AT
        auth.writeBytes(ByteBuffer.allocate(4).putInt(counter).array());
        auth.writeBytes(new byte[16]); // AAGUID
        auth.writeBytes(ByteBuffer.allocate(2).putShort((short) credentialId.length).array());
        auth.writeBytes(credentialId);
        auth.writeBytes(coseKey());
        Map<Object, Object> attestation = new LinkedHashMap<>();
        attestation.put("fmt", "none");
        attestation.put("attStmt", new LinkedHashMap<>());
        attestation.put("authData", auth.toByteArray());
        Map<String, Object> response = Map.of(
                "clientDataJSON", B64.encodeToString(clientData),
                "attestationObject", B64.encodeToString(Cbor.encode(attestation)),
                "transports", java.util.List.of("usb"));
        return credentialJson(response);
    }

    /** Answers navigator.credentials.get({publicKey}) for the given options JSON. */
    public String assertion(String getOptionsJson) {
        return assertion(getOptionsJson, origin, false);
    }

    public String assertion(String getOptionsJson, String clientOrigin, boolean corruptSignature) {
        JsonNode pk = publicKey(getOptionsJson);
        String rpId = pk.get("rpId").asString();
        counter++;
        byte[] clientData = clientData("webauthn.get", pk.get("challenge").asString(), clientOrigin);
        ByteArrayOutputStream auth = new ByteArrayOutputStream();
        auth.writeBytes(sha256(rpId.getBytes(StandardCharsets.UTF_8)));
        auth.write(0x01 | 0x04); // UP | UV
        auth.writeBytes(ByteBuffer.allocate(4).putInt(counter).array());
        byte[] authData = auth.toByteArray();
        try {
            Signature s = Signature.getInstance("SHA256withECDSA");
            s.initSign(keyPair.getPrivate());
            s.update(authData);
            s.update(sha256(clientData));
            byte[] sig = s.sign();
            if (corruptSignature) sig[sig.length - 1] ^= 0x01;
            Map<String, Object> response = Map.of(
                    "clientDataJSON", B64.encodeToString(clientData),
                    "authenticatorData", B64.encodeToString(authData),
                    "signature", B64.encodeToString(sig));
            return credentialJson(response);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String credentialJson(Map<String, Object> response) {
        Map<String, Object> cred = new LinkedHashMap<>();
        cred.put("id", B64.encodeToString(credentialId));
        cred.put("rawId", B64.encodeToString(credentialId));
        cred.put("type", "public-key");
        cred.put("response", response);
        cred.put("clientExtensionResults", Map.of());
        return JSON.writeValueAsString(cred);
    }

    private byte[] clientData(String type, String challenge) {
        return clientData(type, challenge, origin);
    }

    private static byte[] clientData(String type, String challenge, String origin) {
        return ("{\"type\":\"" + type + "\",\"challenge\":\"" + challenge + "\",\"origin\":\"" + origin
                + "\",\"crossOrigin\":false}").getBytes(StandardCharsets.UTF_8);
    }

    private static JsonNode publicKey(String optionsJson) {
        JsonNode root = JSON.readTree(optionsJson);
        return root.has("publicKey") ? root.get("publicKey") : root;
    }

    private byte[] coseKey() {
        ECPublicKey pub = (ECPublicKey) keyPair.getPublic();
        Map<Object, Object> key = new LinkedHashMap<>();
        key.put(1, 2);      // kty: EC2
        key.put(3, -7);     // alg: ES256
        key.put(-1, 1);     // crv: P-256
        key.put(-2, fixed32(pub.getW().getAffineX()));
        key.put(-3, fixed32(pub.getW().getAffineY()));
        return Cbor.encode(key);
    }

    private static byte[] fixed32(BigInteger v) {
        byte[] b = v.toByteArray();
        byte[] out = new byte[32];
        int copy = Math.min(32, b.length);
        System.arraycopy(b, b.length - copy, out, 32 - copy, copy);
        return out;
    }

    static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] decode(String b64url) {
        return B64D.decode(b64url);
    }

    /** Just enough CBOR for WebAuthn: maps, text strings, byte strings and small integers. */
    static final class Cbor {
        static byte[] encode(Object value) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            write(out, value);
            return out.toByteArray();
        }

        private static void write(ByteArrayOutputStream out, Object v) {
            if (v instanceof Integer i) {
                if (i >= 0) head(out, 0, i); else head(out, 1, -1L - i);
            } else if (v instanceof byte[] b) {
                head(out, 2, b.length);
                out.writeBytes(b);
            } else if (v instanceof String s) {
                byte[] b = s.getBytes(StandardCharsets.UTF_8);
                head(out, 3, b.length);
                out.writeBytes(b);
            } else if (v instanceof Map<?, ?> m) {
                head(out, 5, m.size());
                for (var e : m.entrySet()) {
                    write(out, e.getKey());
                    write(out, e.getValue());
                }
            } else {
                throw new IllegalArgumentException("Unsupported CBOR value " + v);
            }
        }

        private static void head(ByteArrayOutputStream out, int major, long n) {
            int mt = major << 5;
            if (n < 24) out.write(mt | (int) n);
            else if (n < 256) { out.write(mt | 24); out.write((int) n); }
            else { out.write(mt | 25); out.write((int) (n >> 8)); out.write((int) n & 0xff); }
        }
    }
}
