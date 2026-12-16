package com.elepay.security;

import com.elepay.common.ApiException;
import com.elepay.common.SecretProtector;
import java.util.List;
import javax.crypto.SecretKey;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Encrypts sensitive secrets at rest (API-key signing secrets, webhook secrets, DUKPT IPEKs, tap-tag keys) under the
 * {@link MasterKeyRing}, with a pluggable key-management backend (Dead-End Gate 3).
 *
 * <p>New values are {@code ENC:v2:<keyId>:kek-secrets:A256GCM:...}: AES-256-GCM under an HKDF subkey of the current
 * root key, bound to a caller context (for example {@code api_credential:<id>}). Values written before the ring
 * existed ({@code ENC:v1:...} envelopes whose KEK was the root key itself) still decrypt, and the re-encryption job
 * in {@link KeyRotationMonitor} moves them, and anything under a previous key, to the current key.
 *
 * <p><b>This class is NOT itself a cloud KMS.</b> Key material comes from a {@link KeyManagementBackend}. The bundled
 * {@link EnvVarKeyManagementBackend} uses the ring read from configuration (environment variables or, preferably,
 * mounted secret files). To delegate custody to AWS KMS, GCP KMS or an HSM, implement
 * {@link KeyManagementBackend#loadRing()} to unwrap the root keys with that provider and supply the backend as a bean
 * or through {@code new KmsSecretProvider(yourBackend)}. No cloud SDK is bundled on purpose.
 *
 * <p><b>Fail-closed.</b> There is no hardcoded fallback seed. In production a missing, malformed or published key,
 * or a key id whose recorded check value differs from its configured material, stops the application. Only a
 * non-production profile may use a per-process random key when none is configured.
 */
@Service
public class KmsSecretProvider implements SecretProtector, KeyRotationService.TargetSource {
    private static final List<String> FORBIDDEN_DISK_PREFIXES = List.of(
            "file:", "/etc/", "/tmp/", "/var/", "/home/", "/root/"
    );
    private static final List<String> FORBIDDEN_DISK_SUFFIXES = List.of(
            ".pem", ".key", ".p12", ".jks", ".pfx"
    );

    /**
     * Pluggable source of key material. Implement this to front a real cloud KMS or HSM: {@link #loadRing()} should
     * unwrap the root keys (for example with KMS {@code Decrypt} on wrapped keys kept beside the deployment) and
     * return them as a {@link MasterKeyRing}. The default {@link EnvVarKeyManagementBackend} reads the ring from
     * configuration. Older backends that only implement {@link #loadKek()} get a one-key ring.
     */
    public interface KeyManagementBackend {
        /**
         * Returns a 32-byte AES key. Backends written before the ring existed implement this; the provider treats it
         * as the single root key {@code kms-master-kek}. Must never return a predictable key.
         */
        SecretKey loadKek();

        /** Short human-readable backend name for logs/ops dashboards. Never returns key material. */
        String description();

        /** The versioned root keys. Default: a one-key ring around {@link #loadKek()}. */
        default MasterKeyRing loadRing() {
            return MasterKeyRing.of(LEGACY_KEK_ID, loadKek().getEncoded());
        }
    }

    /** Key id of the single KEK that backends written before the ring existed supply. */
    public static final String LEGACY_KEK_ID = "kms-master-kek";

    /**
     * Local backend: the ring comes from configuration ({@code elepay.vault.master-key}, its id, previous keys, or
     * mounted secret files). Not a cloud KMS; makes no network calls.
     */
    public static final class EnvVarKeyManagementBackend implements KeyManagementBackend {
        private final MasterKeyRing ring;

        public EnvVarKeyManagementBackend(MasterKeyRing ring) {
            this.ring = ring;
        }

        /** One configured key; a blank key gives a random per-process key only when {@code allowEphemeralFallback}. */
        public EnvVarKeyManagementBackend(String masterKeyConfig, boolean allowEphemeralFallback) {
            this(new MasterKeyRing(MasterKeyRing.Config.of(masterKeyConfig, null, null, null, null),
                    !allowEphemeralFallback));
        }

        /** The current key's {@code kek-secrets} subkey; the root key itself is never handed out. */
        @Override
        public SecretKey loadKek() {
            return ring.subkey(ring.currentKeyId(), MasterKeyRing.Purpose.KEK_SECRETS);
        }

        @Override
        public MasterKeyRing loadRing() {
            return ring;
        }

        @Override
        public String description() {
            return "configured master key ring " + ring.keyIds() + " (not a cloud KMS)";
        }
    }

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(KmsSecretProvider.class);

    private final KeyManagementBackend backend;
    private final MasterKeyRing ring;
    private final KeyRotationService keyRotationService;

    @Autowired
    public KmsSecretProvider(MasterKeyRing ring, Environment env, @Autowired(required = false) JdbcClient db) {
        this(new EnvVarKeyManagementBackend(ring), db, com.elepay.common.RuntimeMode.isProduction(env));
    }

    public KmsSecretProvider(String masterKeyConfig, Environment env, JdbcClient db) {
        this(new EnvVarKeyManagementBackend(masterKeyConfig, !com.elepay.common.RuntimeMode.isProduction(env)), db,
                com.elepay.common.RuntimeMode.isProduction(env));
    }

    /** Constructs with an explicit key-management backend (e.g. a cloud KMS/HSM implementation). */
    public KmsSecretProvider(KeyManagementBackend backend) {
        this(backend, null);
    }

    /** Constructs with an explicit backend and an optional JDBC-backed rotation store. */
    public KmsSecretProvider(KeyManagementBackend backend, JdbcClient db) {
        this(backend, db, false);
    }

    private KmsSecretProvider(KeyManagementBackend backend, JdbcClient db, boolean production) {
        this.backend = backend;
        this.ring = backend.loadRing();
        this.keyRotationService = db != null ? new KeyRotationService(db) : new KeyRotationService();
        this.keyRotationService.registerRing(ring, production);
        log.info("Secrets are encrypted under master key '{}' via {}", ring.currentKeyId(), backend.description());
    }

    public KeyManagementBackend backend() {
        return backend;
    }

    public KeyRotationService keyRotationService() {
        return keyRotationService;
    }

    public MasterKeyRing ring() {
        return ring;
    }

    /**
     * Returns true if {@code value} looks like a local disk file path or key file reference,
     * which is forbidden in production so compromised app servers never hold secret files on disk.
     */
    public static boolean isDiskFileSecret(String value) {
        if (value == null || value.isBlank()) return false;
        String trimmed = value.trim().toLowerCase();
        for (String prefix : FORBIDDEN_DISK_PREFIXES) {
            if (trimmed.startsWith(prefix)) return true;
        }
        for (String suffix : FORBIDDEN_DISK_SUFFIXES) {
            if (trimmed.endsWith(suffix)) return true;
        }
        return false;
    }

    private static boolean isEnvelope(String value) {
        return value.startsWith(V1_PREFIX) || value.startsWith(MasterKeyRing.V2_PREFIX);
    }

    private static final String V1_PREFIX = "ENC:v1:";

    /** Encrypts under the current master key ({@code ENC:v2:<keyId>:kek-secrets:...}) bound to {@code aad}. */
    public String wrapSecret(String plaintext, String aad) {
        if (plaintext == null) return null;
        if (isEnvelope(plaintext)) return plaintext;
        return ring.encrypt(MasterKeyRing.Purpose.KEK_SECRETS, plaintext, aad == null ? "" : aad);
    }

    /**
     * Decrypts a stored or configured secret. {@code ENC:v2} values are read with the key their header names;
     * pre-ring {@code ENC:v1} envelopes with whichever ring key wrapped them. Anything else is plain text from
     * before encryption was added and is returned as is.
     */
    public String unwrapSecret(String configuredOrStoredValue, String expectedAad) {
        if (configuredOrStoredValue == null) return null;
        if (isDiskFileSecret(configuredOrStoredValue)) {
            throw new IllegalArgumentException("Disk secret file paths are forbidden by KmsSecretProvider: " + configuredOrStoredValue);
        }
        if (configuredOrStoredValue.startsWith(MasterKeyRing.V2_PREFIX)) {
            try {
                return ring.decrypt(MasterKeyRing.Purpose.KEK_SECRETS, configuredOrStoredValue,
                        expectedAad == null ? "" : expectedAad);
            } catch (IllegalStateException e) {
                throw ApiException.badRequest("aad_mismatch",
                        "AAD mismatch, unknown master key or tampered ciphertext: " + e.getMessage());
            }
        }
        if (!configuredOrStoredValue.startsWith(V1_PREFIX)) {
            return configuredOrStoredValue;
        }
        EnvelopeEncryption.EncryptedField field = EnvelopeEncryption.EncryptedField.deserialize(configuredOrStoredValue);
        if (expectedAad != null && !expectedAad.equals(field.aad())) {
            throw ApiException.badRequest("aad_mismatch", "AAD mismatch: ciphertext is bound to a different context");
        }
        return ring.firstLegacy(root -> EnvelopeEncryption.decrypt(field, root))
                .orElseThrow(() -> ApiException.badRequest("decryption_failed",
                        "Failed to decrypt envelope ciphertext with any configured master key"));
    }

    public String unwrapSecretStrict(String configuredOrStoredValue, String expectedAad) {
        if (configuredOrStoredValue == null) return null;
        if (isDiskFileSecret(configuredOrStoredValue)) {
            throw new IllegalArgumentException("Disk secret file paths are forbidden by KmsSecretProvider: " + configuredOrStoredValue);
        }
        if (!isEnvelope(configuredOrStoredValue)) {
            throw ApiException.badRequest("plaintext_secret_forbidden",
                    "Plaintext secrets are forbidden; expected an ENC:v2 (or pre-ring ENC:v1) envelope");
        }
        return unwrapSecret(configuredOrStoredValue, expectedAad);
    }

    /** True when {@code stored} is already under the current master key. */
    public boolean isCurrent(String stored) {
        return ring.isCurrent(stored);
    }

    /**
     * Re-encrypts an envelope under the current key, keeping its context. The result is decrypted once before it is
     * returned, so a value is only ever replaced by one known to read back.
     */
    public String rewrapSecret(String stored, String aad) {
        if (stored == null || !isEnvelope(stored)) {
            throw new IllegalArgumentException("Only encrypted secrets are re-encrypted");
        }
        String plaintext = unwrapSecret(stored, aad);
        String rewrapped = ring.encrypt(MasterKeyRing.Purpose.KEK_SECRETS, plaintext, aad == null ? "" : aad);
        if (!plaintext.equals(ring.decrypt(MasterKeyRing.Purpose.KEK_SECRETS, rewrapped, aad == null ? "" : aad))) {
            throw new IllegalStateException("Re-encrypted secret did not read back");
        }
        return rewrapped;
    }

    /**
     * The columns that hold secrets wrapped by this provider, with the context each was bound to. The contexts
     * mirror the owning modules (ApiKeys, Webhooks, PosDukptKeyManagementService, PosTapService); a mismatch makes a
     * row fail to decrypt and stay as it is, never lose data. Values never encrypted are left to their owners.
     */
    @Override
    public List<KeyRotationService.ReEncryptionTarget> reEncryptionTargets() {
        return List.of(
                secretTarget("api-credential-signing-secret", "api_credential", "signing_secret", List.of(),
                        r -> "api_credential:" + r.id()),
                secretTarget("webhook-endpoint-secret", "webhook_endpoint", "secret", List.of(),
                        r -> "webhook_endpoint:" + r.id()),
                secretTarget("pos-dukpt-ipek", "pos_terminal_dukpt_key", "encrypted_ipek", List.of("terminal_id"),
                        r -> "dukpt:ipek:" + r.columns().get("terminal_id")),
                secretTarget("pos-tap-point-key", "pos_tap_point", "signing_key", List.of(),
                        r -> "pos_tap_point:" + r.id()));
    }

    private KeyRotationService.ReEncryptionTarget secretTarget(
            String name, String table, String column, List<String> contextColumns,
            java.util.function.Function<KeyRotationService.Row, String> context) {
        return new KeyRotationService.ReEncryptionTarget(name, table, column, contextColumns,
                column + " LIKE 'ENC:%'", null,
                row -> java.util.Map.of(column, rewrapSecret(row.value(), context.apply(row))));
    }
}
