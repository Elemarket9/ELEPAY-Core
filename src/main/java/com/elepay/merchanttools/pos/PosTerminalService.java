package com.elepay.merchanttools.pos;

import com.elepay.common.ApiException;
import com.elepay.common.Idempotency;
import com.elepay.common.SecretCodeHasher;
import com.elepay.identity.ApiKeys;
import com.elepay.merchant.MerchantAccess;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PosTerminalService {
    private static final int PAIRING_TTL_MINUTES = 10;
    private static final int MAX_FAILED_PAIRING_ATTEMPTS = 5;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    static final String PAIRING_PURPOSE = "pos-pairing-code";

    private final JdbcClient db;
    private final ApiKeys apiKeys;
    private final MerchantAccess merchants;
    private final PosDukptKeyManagementService dukptService;
    private final SecretCodeHasher codeHasher;
    private final String defaultCountry;
    private final int pairingTtlMinutes;
    private final int maxFailedPairingAttempts;

    public PosTerminalService(
            JdbcClient db,
            ApiKeys apiKeys,
            MerchantAccess merchants,
            PosDukptKeyManagementService dukptService,
            SecretCodeHasher codeHasher) {
        this(db, apiKeys, merchants, dukptService, codeHasher, PAIRING_TTL_MINUTES, MAX_FAILED_PAIRING_ATTEMPTS, "GH");
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PosTerminalService(
            JdbcClient db,
            ApiKeys apiKeys,
            MerchantAccess merchants,
            PosDukptKeyManagementService dukptService,
            SecretCodeHasher codeHasher,
            @org.springframework.beans.factory.annotation.Value("${elepay.pos.terminal.pairing-ttl-minutes:10}") int pairingTtlMinutes,
            @org.springframework.beans.factory.annotation.Value("${elepay.pos.terminal.max-failed-pairing-attempts:5}") int maxFailedPairingAttempts,
            @org.springframework.beans.factory.annotation.Value("${elepay.pos.terminal.default-country:GH}") String defaultCountry) {
        this.defaultCountry = countryCode(defaultCountry);
        this.db = db;
        this.apiKeys = apiKeys;
        this.merchants = merchants;
        this.dukptService = dukptService;
        this.codeHasher = java.util.Objects.requireNonNull(codeHasher, "codeHasher");
        this.pairingTtlMinutes = pairingTtlMinutes > 0 ? pairingTtlMinutes : PAIRING_TTL_MINUTES;
        this.maxFailedPairingAttempts = maxFailedPairingAttempts > 0 ? maxFailedPairingAttempts : MAX_FAILED_PAIRING_ATTEMPTS;
    }

    /** Shop location captured once at device registration. Not a customer's GPS fix. */
    public record RegulatoryProfile(String city, String region, String country, String address, String location,
                                    String latitude, String longitude, String connectionType, String manufacturer,
                                    Integer manufactureYear, String deviceName, String deviceDescription) {}

    private static String optionalText(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String countryCode(String value) {
        String code = value.trim().toUpperCase(java.util.Locale.ROOT);
        if (!java.util.Locale.getISOCountries(java.util.Locale.IsoCountryCode.PART1_ALPHA2).contains(code)) {
            throw ApiException.badRequest("invalid_country", "Enter a two-letter country code");
        }
        return code;
    }

    private String terminalCountry(RegulatoryProfile profile) {
        return profile == null || optionalText(profile.country()) == null ? defaultCountry : countryCode(profile.country());
    }

    /** Values accepted by the pos_terminal connection_type check constraint (V52). */
    static final java.util.Set<String> CONNECTION_TYPES = java.util.Set.of("NETWORK", "WIRED_PHONE", "WIRELESS_PHONE");

    /** Everyday labels sent by dashboards and older clients, mapped to the regulatory taxonomy. */
    static final java.util.Map<String, String> CONNECTION_ALIASES = java.util.Map.of(
            "WIFI", "NETWORK", "WI_FI", "NETWORK", "ETHERNET", "NETWORK", "LAN", "NETWORK", "INTERNET", "NETWORK",
            "GSM", "WIRELESS_PHONE", "MOBILE_DATA", "WIRELESS_PHONE", "CELLULAR", "WIRELESS_PHONE", "DIAL_UP", "WIRED_PHONE");

    /** Normalizes and validates a connection type so bad input is a 400, not a constraint-violation 409. */
    static String connectionType(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String value = raw.trim().toUpperCase(java.util.Locale.ROOT).replace('-', '_').replace(' ', '_');
        value = CONNECTION_ALIASES.getOrDefault(value, value);
        if (!CONNECTION_TYPES.contains(value)) {
            throw ApiException.badRequest("invalid_connection_type",
                    "Connection type must be one of NETWORK, WIRED_PHONE or WIRELESS_PHONE");
        }
        return value;
    }

    /** Parses a latitude/longitude string, rejecting non-numeric or out-of-range values with a 400. */
    static java.math.BigDecimal coordinate(String raw, String field, int limit) {
        if (raw == null || raw.isBlank()) return null;
        try {
            java.math.BigDecimal value = new java.math.BigDecimal(raw.trim());
            if (value.abs().compareTo(java.math.BigDecimal.valueOf(limit)) > 0) throw new NumberFormatException();
            return value;
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("invalid_" + field, "Enter a valid " + field + " between -" + limit + " and " + limit);
        }
    }

    public record PosTerminal(
            UUID id,
            UUID merchantId,
            UUID branchId,
            String serialNumber,
            String model,
            @com.fasterxml.jackson.annotation.JsonIgnore String pairingCode,
            @com.fasterxml.jackson.annotation.JsonIgnore String secretKey,
            String hardwareFingerprint,
            String status,
            OffsetDateTime pairedAt,
            OffsetDateTime createdAt
    ) {}

    public record RegisteredTerminal(
            UUID id,
            UUID merchantId,
            UUID branchId,
            String serialNumber,
            String model,
            String pairingCode,
            OffsetDateTime pairingCodeExpiresAt,
            String hardwareFingerprint,
            String status,
            OffsetDateTime pairedAt,
            OffsetDateTime createdAt
    ) {}

    public record PairingResult(
            UUID terminalId,
            String serialNumber,
            String status,
            String authToken,
            UUID credentialId,
            String apiKey,
            String signingSecret,
            String initialKsn
    ) {
        public PairingResult(UUID terminalId, String serialNumber, String status, String authToken) {
            this(terminalId, serialNumber, status, authToken, null, null, null, null);
        }
    }

    @Transactional
    public PosTerminal registerTerminal(UUID merchantId, UUID branchId, String serialNumber, String model) {
        return registerTerminal(merchantId, branchId, serialNumber, model, null);
    }

    @Transactional
    public PosTerminal registerTerminal(UUID merchantId, UUID branchId, String serialNumber, String model,
                                        RegulatoryProfile profile) {
        RegisteredTerminal registered = registerTerminalWithPairingCode(merchantId, branchId, serialNumber, model, profile);
        PosTerminal persisted = getTerminal(registered.id()).orElseThrow();
        return new PosTerminal(
                persisted.id(), persisted.merchantId(), persisted.branchId(),
                persisted.serialNumber(), persisted.model(), registered.pairingCode(),
                persisted.secretKey(), persisted.hardwareFingerprint(),
                persisted.status(), persisted.pairedAt(), persisted.createdAt());
    }

    @Transactional
    public RegisteredTerminal registerTerminalWithPairingCode(UUID merchantId, UUID branchId, String serialNumber,
                                                              String model, RegulatoryProfile profile) {
        if (serialNumber == null || serialNumber.isBlank()) {
            throw ApiException.badRequest("invalid_serial", "Terminal serial number is required");
        }
        if (model == null || model.isBlank()) model = "UNSPECIFIED";
        UUID id = UUID.randomUUID();
        String pairingCode = String.format("%06d", SECURE_RANDOM.nextInt(1_000_000));
        String pairingCodeHash = codeHasher.hash(PAIRING_PURPOSE, pairingBinding(merchantId, id), pairingCode);
        OffsetDateTime pairingExpiresAt = OffsetDateTime.now().plusMinutes(pairingTtlMinutes);
        String secretKey = UUID.randomUUID().toString().replace("-", "");

        String connection = profile == null ? null : connectionType(profile.connectionType());
        java.math.BigDecimal lat = profile == null ? null : coordinate(profile.latitude(), "latitude", 90);
        java.math.BigDecimal lon = profile == null ? null : coordinate(profile.longitude(), "longitude", 180);
        db.sql("""
            INSERT INTO pos_terminal (
                id, merchant_id, branch_id, serial_number, model,
                pairing_code, pairing_code_hash, pairing_expires_at, failed_pairing_attempts,
                secret_key, status, created_at,
                city, region, country, address_line, location_description,
                latitude, longitude, connection_type, manufacturer, manufacture_year,
                device_name, device_description, inservice_at
            ) VALUES (
                :id, :merchantId, :branchId, :serialNumber, :model,
                NULL, :pairingCodeHash, :pairingExpiresAt, 0,
                :secretKey, 'INACTIVE', now(),
                :city, :region, :country, :address, :location,
                :lat, :lon, :connection, :manufacturer, :year,
                :deviceName, :description, now()
            )
            """)
            .param("id", id)
            .param("merchantId", merchantId)
            .param("branchId", branchId)
            .param("serialNumber", serialNumber)
            .param("model", model)
            .param("pairingCodeHash", pairingCodeHash)
            .param("pairingExpiresAt", pairingExpiresAt)
            .param("secretKey", secretKey)
            .param("city", profile == null ? null : optionalText(profile.city()))
            .param("region", profile == null ? null : optionalText(profile.region()))
            .param("country", terminalCountry(profile))
            .param("address", profile == null ? null : profile.address())
            .param("location", profile == null ? null : profile.location())
            .param("lat", lat)
            .param("lon", lon)
            .param("connection", connection)
            .param("manufacturer", profile == null ? null : profile.manufacturer())
            .param("year", profile == null ? null : profile.manufactureYear())
            .param("deviceName", profile == null ? null : profile.deviceName())
            .param("description", profile == null ? null : profile.deviceDescription())
            .update();
        PosTerminal persisted = getTerminal(id).orElseThrow();
        return new RegisteredTerminal(
                persisted.id(), persisted.merchantId(), persisted.branchId(),
                persisted.serialNumber(), persisted.model(), pairingCode, pairingExpiresAt,
                persisted.hardwareFingerprint(), persisted.status(),
                persisted.pairedAt(), persisted.createdAt());
    }

    @Transactional
    public PosTerminal saveRegulatory(UUID terminalId, RegulatoryProfile profile) {
        String connection = connectionType(profile.connectionType());
        java.math.BigDecimal lat = coordinate(profile.latitude(), "latitude", 90);
        java.math.BigDecimal lon = coordinate(profile.longitude(), "longitude", 180);
        if (optionalText(profile.city()) == null || lat == null || lon == null || connection == null) {
            throw ApiException.badRequest("device_location_required",
                    "Device registration needs city, country, connection type and the shop's latitude and longitude");
        }
        int updated = db.sql("""
                UPDATE pos_terminal SET city = :city, region = :region, country = :country,
                    address_line = :address, location_description = :location,
                    latitude = :lat, longitude = :lon, connection_type = :connection,
                    manufacturer = :manufacturer, manufacture_year = :year,
                    device_name = coalesce(:deviceName, device_name),
                    device_description = :description,
                    inservice_at = coalesce(inservice_at, created_at)
                WHERE id = :id""")
                .param("city", optionalText(profile.city())).param("region", optionalText(profile.region()))
                .param("country", terminalCountry(profile)).param("address", profile.address())
                .param("location", profile.location())
                .param("lat", lat)
                .param("lon", lon)
                .param("connection", connection)
                .param("manufacturer", profile.manufacturer()).param("year", profile.manufactureYear())
                .param("deviceName", profile.deviceName()).param("description", profile.deviceDescription())
                .param("id", terminalId).update();
        if (updated == 0) throw ApiException.notFound("Terminal not found");
        return getTerminal(terminalId).orElseThrow();
    }

    public Optional<PosTerminal> getTerminal(UUID id) {
        return db.sql("""
            SELECT id, merchant_id, branch_id, serial_number, model,
                   pairing_code, secret_key, hardware_fingerprint, status,
                   paired_at, created_at
            FROM pos_terminal WHERE id = :id
            """)
            .param("id", id)
            .query(PosTerminal.class)
            .optional();
    }

    public Optional<PosTerminal> findBySerialNumber(String serialNumber) {
        return db.sql("""
            SELECT id, merchant_id, branch_id, serial_number, model,
                   pairing_code, secret_key, hardware_fingerprint, status,
                   paired_at, created_at
            FROM pos_terminal WHERE serial_number = :serialNumber
            """)
            .param("serialNumber", serialNumber)
            .query(PosTerminal.class)
            .optional();
    }

    public List<PosTerminal> listTerminals(UUID merchantId) {
        return db.sql("""
            SELECT id, merchant_id, branch_id, serial_number, model,
                   pairing_code, secret_key, hardware_fingerprint, status,
                   paired_at, created_at
            FROM pos_terminal WHERE merchant_id = :merchantId
            ORDER BY created_at DESC
            """)
            .param("merchantId", merchantId)
            .query(PosTerminal.class)
            .list();
    }

    @Transactional(noRollbackFor = ApiException.class)
    public PairingResult pairTerminal(String serialNumber, String pairingCode, String hardwareFingerprint) {
        return pairTerminalInternal(null, serialNumber, pairingCode, hardwareFingerprint, null, null, null, false);
    }

    @Transactional(noRollbackFor = ApiException.class)
    public PairingResult pairTerminal(
            String merchantCode,
            String serialNumber,
            String pairingCode,
            String hardwareFingerprint,
            String attestationPublicKey,
            String attestationFormat,
            String attestationSignatureBase64) {
        return pairTerminalInternal(
                merchantCode, serialNumber, pairingCode, hardwareFingerprint,
                attestationPublicKey, attestationFormat, attestationSignatureBase64, true);
    }

    private PairingResult pairTerminalInternal(
            String merchantCode,
            String serialNumber,
            String pairingCode,
            String hardwareFingerprint,
            String attestationPublicKey,
            String attestationFormat,
            String attestationSignatureBase64,
            boolean requireAttestation) {
        if (serialNumber == null || serialNumber.isBlank()) {
            throw ApiException.badRequest("invalid_serial", "Terminal serial number is required");
        }
        PosTerminal terminal = findBySerialNumber(serialNumber)
                .orElseThrow(() -> ApiException.notFound("terminal_not_found", "Terminal not found with serial: " + serialNumber));
        UUID merchantId = terminal.merchantId();

        TerminalAttestation.Format verifiedFormat = null;
        if (requireAttestation) {
            if (merchantCode == null || !merchantCode.matches("\\d{6}")) {
                throw ApiException.badRequest("pairing_failed", "Invalid merchant code or pairing code");
            }
            MerchantAccess.Merchant merchant = merchants.findByCode(merchantCode)
                    .orElseThrow(() -> ApiException.badRequest("pairing_failed", "Invalid merchant code or pairing code"));
            if (!merchantId.equals(merchant.id())) {
                throw ApiException.badRequest("pairing_failed", "Invalid merchant code or pairing code");
            }
            String canonicalChallenge = "pos-pair:" + merchantCode + ":" + serialNumber + ":" + (pairingCode == null ? "" : pairingCode);
            verifiedFormat = TerminalAttestation.verify(
                    attestationFormat, attestationPublicKey, attestationSignatureBase64, canonicalChallenge);
        }

        // Serialize pairing attempts per merchant so concurrent guesses cannot bypass the 5-attempt lockout
        db.sql("SELECT pg_advisory_xact_lock(hashtextextended('pos-pairing:' || :m, 0))")
                .param("m", merchantId.toString())
                .query((rs, n) -> 1)
                .single();

        record PairingState(String status, String pairingCodeHash, OffsetDateTime pairingExpiresAt, int failedAttempts) {}
        PairingState state = db.sql("""
            SELECT status, pairing_code_hash, pairing_expires_at, failed_pairing_attempts
            FROM pos_terminal
            WHERE id = :id
            FOR UPDATE
            """)
                .param("id", terminal.id())
                .query((rs, i) -> new PairingState(
                        rs.getString("status"),
                        rs.getString("pairing_code_hash"),
                        rs.getObject("pairing_expires_at", OffsetDateTime.class),
                        rs.getInt("failed_pairing_attempts")))
                .single();

        boolean codeValid = pairingCode != null
                && pairingCode.matches("\\d{6}")
                && state.pairingCodeHash() != null
                && state.pairingExpiresAt() != null
                && state.pairingExpiresAt().isAfter(OffsetDateTime.now())
                && state.failedAttempts() < maxFailedPairingAttempts
                && "INACTIVE".equals(state.status())
                && codeHasher.matches(state.pairingCodeHash(), PAIRING_PURPOSE, pairingBinding(merchantId, terminal.id()),
                        pairingCode, SecretCodeHasher.isKeyedFormat(state.pairingCodeHash())
                                ? null : legacyPairingHash(merchantId, pairingCode));

        if (!codeValid) {
            db.sql("""
                UPDATE pos_terminal
                SET failed_pairing_attempts = failed_pairing_attempts + 1
                WHERE id = :id AND status = 'INACTIVE'
                """)
                    .param("id", terminal.id())
                    .update();
            throw ApiException.badRequest("pairing_failed", "Invalid, expired, or locked pairing code");
        }

        ApiKeys.Created credential = apiKeys.createPosTerminal(
                merchantId,
                "pos-terminal:" + serialNumber,
                "pos-pairing");

        PosDukptKeyManagementService.TerminalDukptProfile dukpt =
                dukptService.provisionTerminal(terminal.id(), merchantId, null);
        String ksnPrefix = dukpt.initialKsn().substring(0, 15);
        // Store only the format that was actually verified, never the raw client-supplied string.
        String resolvedFormat = verifiedFormat != null ? verifiedFormat.name() : null;

        int paired = db.sql("""
            UPDATE pos_terminal
            SET status = 'ACTIVE',
                hardware_fingerprint = :fp,
                paired_at = now(),
                pairing_code_hash = NULL,
                pairing_expires_at = NULL,
                attestation_public_key = :attPub,
                attestation_format = :attFmt,
                credential_id = :credId,
                dukpt_ksn_prefix = :ksnPrefix
            WHERE id = :id AND status = 'INACTIVE'
            """)
            .param("fp", hardwareFingerprint)
            .param("attPub", attestationPublicKey)
            .param("attFmt", resolvedFormat)
            .param("credId", credential.id())
            .param("ksnPrefix", ksnPrefix)
            .param("id", terminal.id())
            .update();

        if (paired != 1) {
            throw ApiException.conflict("pairing_already_used", "Terminal pairing was already used");
        }
        String authToken = "POS_" + credential.secret();
        return new PairingResult(
                terminal.id(),
                serialNumber,
                "ACTIVE",
                authToken,
                credential.id(),
                credential.apiKey(),
                credential.signingSecret(),
                dukpt.initialKsn());
    }

    @Transactional
    public PosTerminal updateStatus(UUID terminalId, String status) {
        db.sql("""
            UPDATE pos_terminal
            SET status = :status
            WHERE id = :id
            """)
            .param("status", status)
            .param("id", terminalId)
            .update();

        return getTerminal(terminalId).orElseThrow();
    }

    private static String pairingBinding(UUID merchantId, UUID terminalId) {
        return merchantId + ":" + terminalId;
    }

    /** The merchant-salted SHA-256 used before keyed hashing; only compared against codes already issued. */
    static String legacyPairingHash(UUID merchantId, String code) {
        return Idempotency.sha256("pos-pairing:" + merchantId + ":" + code);
    }
}
