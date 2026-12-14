package com.elepay.rails;

import com.elepay.common.qr.EmvcoQr;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Direct GhIPSS (Ghana Interbank Payment and Settlement Systems) Instant Pay (GIP)
 * and GhQR payment adapter.
 * Connects directly to the national clearing and settlement switch for instant
 * interbank credit transfers and EMVCo-compliant GhQR payments.
 *
 * <p><strong>Fee Structure:</strong> Flat fee of 50 pesewas (0.50 GHS) per interbank transfer.
 * <p><strong>Authentication:</strong> API Key and HMAC-SHA256 payload signing ({@code X-GhIPSS-Signature}).
 * <p><strong>Callbacks:</strong> Authoritative HMAC-SHA256 verification in {@code x-ghipss-signature}.
 */
@Component
@ConditionalOnProperty(name = "elepay.rails.ghipss.enabled", havingValue = "true")
public class GhipssInstantPayRail implements PaymentRail {
    private static final Logger log = LoggerFactory.getLogger(GhipssInstantPayRail.class);

    public static final long FLAT_FEE_PESEWAS = 50L;

    public record Credentials(String institutionCode, String apiKey, String signingSecret, String webhookSecret) {
        public boolean isValid() {
            return institutionCode != null && !institutionCode.isBlank()
                    && apiKey != null && !apiKey.isBlank()
                    && signingSecret != null && !signingSecret.isBlank();
        }
    }

    public record GhQrVerification(
            boolean valid,
            String reference,
            Long amountPesewas,
            String currency,
            String merchantName,
            String terminalId,
            String errorMessage
    ) {
        public static GhQrVerification invalid(String message) {
            return new GhQrVerification(false, null, null, null, null, null, message);
        }
    }

    private record Response(int status, String body, String contentType) {}

    private final URI base;
    private final Credentials credentials;
    private final ObjectMapper json;
    private final NetworkHealthDetector health;
    private final HttpClient client;

    /**
     * GhIPSS institution codes for mobile money wallets ({@code mtn=...,telecel=...}), as issued by GhIPSS.
     * A network with no code here is never routed through GhIPSS.
     */
    private Map<String, String> walletInstitutions = Map.of();
    /** Route wallet payouts through GhIPSS when the network's own adapter is not connected (gap M-1). */
    private boolean mobileMoneyFallback = false;
    /** GhQR scheme identifier for tag 26 (the GhIPSS-assigned value in production; gap Q-2). */
    private String ghQrSchemeId = EmvcoQr.REVERSE_DOMAIN;
    private String ghQrMerchantCity = EmvcoQr.DEFAULT_CITY;
    private String ghQrMcc = EmvcoQr.DEFAULT_MCC;
    private com.elepay.common.SettingValues settings = com.elepay.common.SettingValues.DEFAULTS;

    /** Business values (fees, limits) come from the console, never the environment. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlatformSettings(com.elepay.common.PlatformSettings platformSettings) {
        this.settings = com.elepay.common.SettingValues.orDefaults(platformSettings);
    }
    private Duration requestTimeout = Duration.ofSeconds(15);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRailTuning(
            @Value("${elepay.rails.ghipss.request-timeout-seconds:15}") long requestTimeoutSeconds
    ) {
        if (requestTimeoutSeconds > 0) this.requestTimeout = Duration.ofSeconds(requestTimeoutSeconds);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void configureInteroperability(
            @Value("${elepay.rails.ghipss.wallet-institutions:}") String walletInstitutions,
            @Value("${elepay.rails.ghipss.mobile-money-fallback:false}") boolean mobileMoneyFallback,
            @Value("${elepay.ghqr.scheme-id:" + EmvcoQr.REVERSE_DOMAIN + "}") String ghQrSchemeId,
            @Value("${elepay.ghqr.merchant-city:" + EmvcoQr.DEFAULT_CITY + "}") String ghQrMerchantCity,
            @Value("${elepay.ghqr.mcc:" + EmvcoQr.DEFAULT_MCC + "}") String ghQrMcc) {
        this.walletInstitutions = parseInstitutions(walletInstitutions);
        this.mobileMoneyFallback = mobileMoneyFallback;
        this.ghQrSchemeId = ghQrSchemeId == null || ghQrSchemeId.isBlank() ? EmvcoQr.REVERSE_DOMAIN : ghQrSchemeId.trim();
        this.ghQrMerchantCity = ghQrMerchantCity == null || ghQrMerchantCity.isBlank() ? EmvcoQr.DEFAULT_CITY : ghQrMerchantCity;
        this.ghQrMcc = ghQrMcc == null || !ghQrMcc.matches("\\d{4}") ? EmvcoQr.DEFAULT_MCC : ghQrMcc;
        if (EmvcoQr.REVERSE_DOMAIN.equals(this.ghQrSchemeId)) {
            log.warn("elepay.ghqr.scheme-id is not set: GhQR codes carry ELEPAY's own identifier and only ELEPAY "
                    + "apps can pay them. Set the GhIPSS-assigned scheme identifier for interoperable GhQR.");
        }
    }

    static Map<String, String> parseInstitutions(String spec) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        if (spec == null || spec.isBlank()) return Map.of();
        for (String pair : spec.split(",")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2 && !kv[0].isBlank() && !kv[1].isBlank()) {
                out.put(kv[0].trim().toLowerCase(Locale.ROOT), kv[1].trim());
            }
        }
        return Map.copyOf(out);
    }

    /** GhIPSS institution code for a wallet network, if configured. */
    public java.util.Optional<String> walletInstitution(String network) {
        return network == null ? java.util.Optional.empty()
                : java.util.Optional.ofNullable(walletInstitutions.get(network.toLowerCase(Locale.ROOT)));
    }

    public boolean routesMobileMoney(String network) {
        return mobileMoneyFallback && walletInstitution(network).isPresent();
    }

    static boolean isBankCode(String network) {
        return network != null && network.trim().toUpperCase(Locale.ROOT).matches("^[A-Z0-9]{2,20}$")
                && !Set.of("GHIPSS", "BANK").contains(network.trim().toUpperCase(Locale.ROOT));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public GhipssInstantPayRail(
            ObjectMapper json,
            NetworkHealthDetector health,
            @Value("${elepay.rails.ghipss.base-url:}") String baseUrl,
            @Value("${elepay.rails.ghipss.institution-code:}") String institutionCode,
            @Value("${elepay.rails.ghipss.api-key:}") String apiKey,
            @Value("${elepay.rails.ghipss.signing-secret:}") String signingSecret,
            @Value("${elepay.rails.ghipss.webhook-secret:}") String webhookSecret,
            @Value("${elepay.rails.ghipss.connect-timeout-seconds:5}") long connectTimeoutSeconds
    ) {
        this(
                json,
                health,
                (baseUrl == null || baseUrl.isBlank()) ? URI.create("https://gip.ghipss.com") : productionBase(baseUrl),
                new Credentials(institutionCode, apiKey, signingSecret, webhookSecret),
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(Math.max(1L, connectTimeoutSeconds)))
                        .followRedirects(HttpClient.Redirect.NEVER).build()
        );
    }

    public GhipssInstantPayRail(
            ObjectMapper json,
            NetworkHealthDetector health,
            String baseUrl,
            String institutionCode,
            String apiKey,
            String signingSecret,
            String webhookSecret
    ) {
        this(json, health, baseUrl, institutionCode, apiKey, signingSecret, webhookSecret, 5L);
    }

    public GhipssInstantPayRail(
            ObjectMapper json,
            NetworkHealthDetector health,
            URI baseUri,
            Credentials credentials,
            HttpClient client
    ) {
        this.base = baseUri;
        this.credentials = credentials;
        this.json = json;
        this.health = health;
        this.client = client != null ? client : HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    public static URI productionBase(String url) {
        if (url == null || url.isBlank()) {
            return URI.create("https://gip.ghipss.com");
        }
        URI u = URI.create(url);
        if (!"https".equalsIgnoreCase(u.getScheme()) || u.getHost() == null
                || !Set.of("gip.ghipss.com", "api.ghipss.com", "switch.ghipss.com")
                        .contains(u.getHost().toLowerCase(Locale.ROOT))
                || u.getUserInfo() != null || u.getQuery() != null || u.getFragment() != null
                || (u.getPort() != -1 && u.getPort() != 443)
                || !(u.getPath().isEmpty() || u.getPath().equals("/"))) {
            throw new IllegalStateException("Use an approved GhIPSS production HTTPS API origin");
        }
        return u;
    }

    public boolean isConfigured() {
        return credentials != null && credentials.isValid();
    }

    @Override
    public String name() {
        return "ghipss";
    }

    @Override
    public boolean supports(String direction, String channel, String network) {
        if ("refund".equals(direction)) {
            return true; // a refund goes back over the rail that took the payment
        }
        if (!Set.of("charge", "payout").contains(direction)) {
            return false;
        }
        if ("ghqr".equalsIgnoreCase(channel)) {
            return "charge".equals(direction)
                    && (network == null || "ghipss".equalsIgnoreCase(network) || "bank".equalsIgnoreCase(network));
        }
        if ("bank".equalsIgnoreCase(channel)) {
            // A payout must name the receiving bank: GhIPSS routes on that institution code (gap B-1).
            if ("payout".equals(direction)) return isBankCode(network);
            return network == null
                    || network.isBlank()
                    || "ghipss".equalsIgnoreCase(network)
                    || "bank".equalsIgnoreCase(network)
                    || isBankCode(network);
        }
        if ("momo".equalsIgnoreCase(channel)) {
            // Mobile money interoperability: credit any network's wallet through GhIPSS when enabled.
            return "payout".equals(direction) && routesMobileMoney(network);
        }
        return false;
    }

    public static UUID sessionId(String direction, String reference) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(
                    ("elepay:ghipss:gip:v1:" + direction + ":" + reference).getBytes(StandardCharsets.UTF_8));
            bytes[6] = (byte) ((bytes[6] & 0x0f) | 0x40);
            bytes[8] = (byte) ((bytes[8] & 0x3f) | 0x80);
            ByteBuffer b = ByteBuffer.wrap(bytes);
            return new UUID(b.getLong(), b.getLong());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String computeHmac(String secret, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC computation failed", e);
        }
    }

    // ==================== GhQR Implementation ====================

    /**
     * Generates a standard EMVCo Merchant-Presented Mode (MPM) GhQR payload.
     * Complies with Bank of Ghana national GhQR standards and Algorithm 022.
     */
    public String generateGhQrPayload(
            String reference,
            long amountPesewas,
            String merchantName,
            String merchantCity,
            String terminalId
    ) {
        String pointOfInitiation = amountPesewas > 0 ? EmvcoQr.POINT_DYNAMIC : EmvcoQr.POINT_STATIC;
        String name = (merchantName != null && !merchantName.isBlank()) ? merchantName : "ELEPAY Merchant";
        String city = (merchantCity != null && !merchantCity.isBlank()) ? merchantCity : ghQrMerchantCity;
        String term = (terminalId != null && !terminalId.isBlank()) ? terminalId : "ELE01";

        EmvcoQr.Builder builder = EmvcoQr.builder()
                .pointOfInitiation(pointOfInitiation)
                .schemeId(ghQrSchemeId)
                .merchantCode(credentials != null ? credentials.institutionCode() : "ELEPAY")
                .terminalLabel(term)
                .merchantCategoryCode(ghQrMcc)
                .currency(EmvcoQr.DEFAULT_CURRENCY_GHS)
                .countryCode(EmvcoQr.DEFAULT_COUNTRY)
                .merchantName(name)
                .merchantCity(city)
                .reference(reference);

        if (amountPesewas > 0) {
            builder.amount(BigDecimal.valueOf(amountPesewas, 2).toPlainString());
        }

        return builder.build();
    }

    /**
     * Verifies and decodes a GhQR payload, validating the EMVCo format,
     * Ghana country/currency codes, and Tag 63 CRC-16 checksum.
     */
    public GhQrVerification verifyGhQrPayload(String qrPayload) {
        if (qrPayload == null || qrPayload.length() < 20) {
            return GhQrVerification.invalid("QR payload is too short or empty");
        }

        try {
            EmvcoQr.Decoded decoded = EmvcoQr.decode(qrPayload);
            if (!decoded.valid()) {
                return GhQrVerification.invalid("Invalid QR CRC checksum or format indicator");
            }
            if (!"GH".equalsIgnoreCase(decoded.countryCode())) {
                return GhQrVerification.invalid("Invalid country code in GhQR: " + decoded.countryCode());
            }
            if (!EmvcoQr.DEFAULT_CURRENCY_GHS.equals(decoded.currency())) {
                return GhQrVerification.invalid("Invalid currency code in GhQR: " + decoded.currency());
            }

            Long amountPesewas = null;
            if (decoded.amount() != null && !decoded.amount().isBlank()) {
                amountPesewas = new BigDecimal(decoded.amount()).movePointRight(2).longValueExact();
            }

            String ref = decoded.additionalData() != null ? decoded.additionalData().get("05") : null;

            return new GhQrVerification(
                    true,
                    ref,
                    amountPesewas,
                    "GHS",
                    decoded.merchantName(),
                    decoded.merchantCode(),
                    null
            );
        } catch (Exception e) {
            return GhQrVerification.invalid("Malformed GhQR payload: " + e.getMessage());
        }
    }

    // ==================== Payment Rail Processing ====================

    @Override
    public Result charge(Charge request) {
        if (!supports("charge", request.channel(), request.network())) {
            return new Result(Status.FAILED, null, request.amount(), request.currency(), null, null, "Unsupported GhIPSS destination");
        }
        if (!isConfigured()) {
            return Result.unavailable("GhIPSS Instant Pay production credentials not configured for charge");
        }

        if ("ghqr".equalsIgnoreCase(request.channel())) {
            // The payer must see the merchant, never their own name (gap Q-3).
            String qrPayload = generateGhQrPayload(
                    request.reference(),
                    request.amount(),
                    merchantNameFrom(request.description(), request.reference()),
                    null,
                    null
            );
            String railRef = "GIP-QR-" + request.reference();
            return new Result(Status.PENDING, railRef, request.amount(), request.currency(), flatFeePesewas(), qrPayload,
                    "GhQR dynamic payment payload generated");
        }

        return submitTransfer("charge", request.reference(), request.amount(), request.currency(),
                request.network(), "BANK", request.msisdn(), request.customerName(), request.description());
    }

    @Override
    public Result payout(Payout request) {
        if (!supports("payout", request.type(), request.network())) {
            return new Result(Status.FAILED, null, request.amount(), request.currency(), null, null, "Unsupported GhIPSS destination");
        }
        if (!isConfigured()) {
            return Result.unavailable("GhIPSS Instant Pay production credentials not configured for payout");
        }
        boolean wallet = "momo".equalsIgnoreCase(request.type());
        String institution = wallet ? walletInstitution(request.network()).orElse(null) : request.network().trim();
        return submitTransfer("payout", request.reference(), request.amount(), request.currency(),
                institution, wallet ? "MOBILE_MONEY" : "BANK",
                request.accountNumber(), request.accountName(), request.description());
    }

    /**
     * Returns money by crediting the account the original payment came from (gap B-2). GIP has no reversal of
     * a settled instant transfer, so a refund is a new credit transfer referencing the original.
     */
    @Override
    public Result refund(Refund request) {
        if (!isConfigured()) {
            return Result.unavailable("GhIPSS Instant Pay production credentials not configured for refund");
        }
        if (request.msisdn() == null || request.msisdn().isBlank()) {
            return new Result(Status.FAILED, null, request.amount(), request.currency(), null, null,
                    "GhIPSS refund needs the original account; refund this payment manually");
        }
        String network = request.network();
        boolean wallet = routesMobileMoney(network);
        String institution = wallet ? walletInstitution(network).orElse(null) : (isBankCode(network) ? network.trim() : null);
        if (institution == null) {
            return new Result(Status.FAILED, null, request.amount(), request.currency(), null, null,
                    "GhIPSS refund needs the original bank or wallet institution; refund this payment manually");
        }
        return submitTransfer("refund", request.reference(), request.amount(), request.currency(),
                institution, wallet ? "MOBILE_MONEY" : "BANK", request.msisdn(), null,
                "Refund " + (request.originalReference() == null ? "" : request.originalReference()));
    }

    /** Checkout descriptions are "{merchant} {reference}"; the QR shows the merchant part. */
    static String merchantNameFrom(String description, String reference) {
        if (description == null || description.isBlank()) return "ELEPAY Merchant";
        String d = description.trim();
        if (reference != null && d.endsWith(" " + reference)) d = d.substring(0, d.length() - reference.length() - 1).trim();
        return d.isBlank() ? "ELEPAY Merchant" : d;
    }

    private Result submitTransfer(
            String direction,
            String ref,
            long amount,
            String currency,
            String destinationInstitution,
            String destinationType,
            String accountNumber,
            String accountName,
            String narrative
    ) {
        if (amount <= 0 || !"GHS".equals(currency)) {
            return new Result(Status.FAILED, null, amount, currency, null, null, "Invalid Ghana currency or amount");
        }
        boolean credit = !"charge".equals(direction);
        if (credit && (destinationInstitution == null || destinationInstitution.isBlank())) {
            return new Result(Status.FAILED, null, amount, currency, null, null,
                    "GhIPSS transfer needs the receiving bank or wallet institution code");
        }
        long start = System.currentTimeMillis();
        String session = sessionId(direction, ref).toString().replace("-", "").substring(0, 24);
        String railRef = "GIP-" + ref;

        try {
            String endpoint = direction.equals("charge") ? "/gip/v1/direct-debit" : "/gip/v1/transfer";
            Map<String, Object> bodyMap = new java.util.LinkedHashMap<>();
            bodyMap.put("sessionID", session);
            bodyMap.put("channelCode", "7");
            bodyMap.put("institutionCode", credentials.institutionCode());
            // Receiving (credit) or paying (debit) institution: the switch routes on it.
            bodyMap.put("destinationInstitutionCode", destinationInstitution != null ? destinationInstitution : "");
            bodyMap.put("destinationType", destinationType);
            bodyMap.put("accountNumber", accountNumber != null ? accountNumber : "");
            bodyMap.put("accountName", accountName != null ? accountName : "Account Holder");
            bodyMap.put("amount", BigDecimal.valueOf(amount, 2).toPlainString());
            bodyMap.put("currency", currency);
            bodyMap.put("paymentReference", ref);
            bodyMap.put("narrative", MtnProductionRail.sanitizeNote(narrative, ref));
            String payload = json.writeValueAsString(bodyMap);
            String signature = computeHmac(credentials.signingSecret(), payload);

            HttpRequest req = buildRequest(endpoint)
                    .header("X-GhIPSS-Institution-Code", credentials.institutionCode())
                    .header("X-GhIPSS-API-Key", credentials.apiKey())
                    .header("X-GhIPSS-Signature", signature)
                    .header("X-Session-ID", session)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload)).build();

            Response response = send(req);
            long latency = System.currentTimeMillis() - start;
            boolean accepted = (response.status() == 200 || response.status() == 202) && !isNonJsonWafResponse(response);
            health.record(name(), accepted, false, latency);

            if (isNonJsonWafResponse(response)) {
                return Result.unknown("GhIPSS request rejected by upstream WAF (non-JSON HTML response)");
            }
            if (response.status() == 200 || response.status() == 202) {
                JsonNode root;
                try {
                    root = json.readTree(response.body());
                } catch (RuntimeException parseError) {
                    return Result.unknown("GhIPSS switch returned invalid non-JSON response");
                }
                String responseCode = root.path("responseCode").asString("");
                if ("00".equals(responseCode)) {
                    // Synchronous instant clearing confirmed
                    String txnId = root.path("gipTransactionId").asString(session);
                    return new Result(Status.SUCCEEDED, txnId, amount, currency, flatFeePesewas(), null,
                            "GhIPSS Instant Pay interbank transfer settled");
                }
                if ("09".equals(responseCode) || "96".equals(responseCode) || responseCode.isBlank()) {
                    return new Result(Status.PENDING, railRef, amount, currency, flatFeePesewas(), null,
                            "GhIPSS interbank clearing in progress");
                }
                return new Result(Status.FAILED, railRef, amount, currency, flatFeePesewas(), null,
                        "GhIPSS transfer declined: code " + responseCode);
            }

            if (response.status() == 400 || response.status() == 422) {
                return new Result(Status.FAILED, null, amount, currency, flatFeePesewas(), null,
                        "GhIPSS switch rejected request: " + response.body());
            }

            return Result.unknown("GhIPSS transfer outcome requires status verification");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Result.unknown("GhIPSS request interrupted");
        } catch (HttpTimeoutException e) {
            health.record(name(), false, true, System.currentTimeMillis() - start);
            return Result.unknown("GhIPSS clearing switch timeout; query status");
        } catch (Exception e) {
            health.record(name(), false, false, System.currentTimeMillis() - start);
            return Result.unknown("GhIPSS switch unavailable: " + e.getMessage());
        }
    }

    // ==================== Name enquiry (gaps M-2, B-3) ====================

    /**
     * Asks GhIPSS for the registered name of a bank account or wallet before money is sent. Returns the name
     * the account system holds, NOT_FOUND when GhIPSS says the account does not exist (ISO 8583 response 14
     * "invalid account" or 25 "unable to locate record"), and UNAVAILABLE for anything else.
     */
    public NameVerification.Result nameEnquiry(String destinationInstitution, String destinationType, String account) {
        String source = "ghipss_name_enquiry";
        if (!isConfigured() || destinationInstitution == null || destinationInstitution.isBlank()
                || account == null || account.isBlank()) {
            return NameVerification.Result.unavailable(source);
        }
        long start = System.currentTimeMillis();
        try {
            String session = sessionId("nec", destinationInstitution + ":" + account + ":" + start)
                    .toString().replace("-", "").substring(0, 24);
            Map<String, Object> bodyMap = new java.util.LinkedHashMap<>();
            bodyMap.put("sessionID", session);
            bodyMap.put("channelCode", "7");
            bodyMap.put("institutionCode", credentials.institutionCode());
            bodyMap.put("destinationInstitutionCode", destinationInstitution);
            bodyMap.put("destinationType", destinationType);
            bodyMap.put("accountNumber", account);
            String payload = json.writeValueAsString(bodyMap);
            HttpRequest req = buildRequest("/gip/v1/name-enquiry")
                    .header("X-GhIPSS-Institution-Code", credentials.institutionCode())
                    .header("X-GhIPSS-API-Key", credentials.apiKey())
                    .header("X-GhIPSS-Signature", computeHmac(credentials.signingSecret(), payload))
                    .header("X-Session-ID", session)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload)).build();
            Response response = send(req);
            health.record(name(), response.status() == 200, false, System.currentTimeMillis() - start);
            if (response.status() != 200 || isNonJsonWafResponse(response)) {
                return NameVerification.Result.unavailable(source);
            }
            return parseNameEnquiry(json.readTree(response.body()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return NameVerification.Result.unavailable(source);
        } catch (Exception e) {
            health.record(name(), false, e instanceof HttpTimeoutException, System.currentTimeMillis() - start);
            return NameVerification.Result.unavailable(source);
        }
    }

    static NameVerification.Result parseNameEnquiry(JsonNode node) {
        String code = node.path("responseCode").asString("");
        String accountName = node.path("accountName").asString("").trim();
        if ("00".equals(code) && !accountName.isBlank()) {
            return new NameVerification.Result(NameVerification.Outcome.VERIFIED, accountName, "ghipss_name_enquiry");
        }
        if ("14".equals(code) || "25".equals(code)) {
            return new NameVerification.Result(NameVerification.Outcome.NOT_FOUND, null, "ghipss_name_enquiry");
        }
        return NameVerification.Result.unavailable("ghipss_name_enquiry");
    }

    @Override
    public Result query(String direction, String reference, String railReference) {
        if (!Set.of("charge", "payout", "refund").contains(direction)) {
            return Result.unknown("Unsupported GhIPSS query direction: " + direction);
        }
        if (!isConfigured()) {
            return Result.unavailable("GhIPSS Instant Pay production credentials not configured for query");
        }
        long start = System.currentTimeMillis();
        try {
            HttpRequest req = buildRequest("/gip/v1/query/" + reference)
                    .header("X-GhIPSS-Institution-Code", credentials.institutionCode())
                    .header("X-GhIPSS-API-Key", credentials.apiKey())
                    .GET().build();

            Response response = send(req);
            long latency = System.currentTimeMillis() - start;
            boolean ok = (response.status() == 200 && !isNonJsonWafResponse(response)) || response.status() == 404;
            health.record(name(), ok, false, latency);

            if (isNonJsonWafResponse(response)) {
                return Result.unknown("GhIPSS status query unavailable: upstream returned non-JSON WAF/HTML response");
            }
            if (response.status() == 404) {
                return new Result(Status.NOT_FOUND, null, null, null, null, null, "GhIPSS payment reference not found");
            }
            if (response.status() != 200) {
                return Result.unknown("GhIPSS status query failed: HTTP " + response.status());
            }

            JsonNode statusNode;
            try {
                statusNode = json.readTree(response.body());
            } catch (RuntimeException parseError) {
                return Result.unknown("GhIPSS status query unavailable: invalid non-JSON response");
            }
            return parseStatus(statusNode, reference, flatFeePesewas());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Result.unknown("GhIPSS status request interrupted");
        } catch (HttpTimeoutException e) {
            health.record(name(), false, true, System.currentTimeMillis() - start);
            return Result.unknown("GhIPSS status request timed out");
        } catch (Exception e) {
            health.record(name(), false, false, System.currentTimeMillis() - start);
            return Result.unknown("GhIPSS status query unavailable: " + e.getMessage());
        }
    }

    private long flatFeePesewas() {
        return settings.getLong(RailSettings.GHIPSS_FLAT_FEE);
    }

    public static Result parseStatus(JsonNode node, String reference) {
        return parseStatus(node, reference, FLAT_FEE_PESEWAS);
    }

    static Result parseStatus(JsonNode node, String reference, long feePesewas) {
        String ref = node.path("paymentReference").asString("");
        if (ref.isBlank()) ref = node.path("reference").asString("");
        if (!reference.equals(ref)) {
            return Result.unknown("GhIPSS reference mismatch");
        }

        String responseCode = node.path("responseCode").asString("");
        String status = node.path("status").asString("").toUpperCase(Locale.ROOT);

        if ("09".equals(responseCode) || "96".equals(responseCode) || "PENDING".equals(status)) {
            return new Result(Status.PENDING, null, null, null, null, null, "GhIPSS interbank clearing pending");
        }
        if (!"00".equals(responseCode) && !"SUCCESSFUL".equals(status) && !"COMPLETED".equals(status)) {
            String reason = node.path("narrative").asString("GhIPSS clearing declined (code " + responseCode + ")");
            return new Result(Status.FAILED, null, null, null, null, null, reason);
        }

        try {
            long amount = new BigDecimal(node.path("amount").asString("")).movePointRight(2).longValueExact();
            String currency = node.path("currency").asString("");
            String financialId = node.path("gipTransactionId").asString("");
            if (financialId.isBlank()) financialId = node.path("sessionID").asString("");
            if (amount <= 0 || !"GHS".equals(currency) || financialId.isBlank()) {
                return Result.unknown("GhIPSS success lacks financial evidence");
            }
            return new Result(Status.SUCCEEDED, financialId, amount, currency, feePesewas, null,
                    "GhIPSS interbank clearing confirmed");
        } catch (RuntimeException e) {
            return Result.unknown("GhIPSS amount evidence malformed");
        }
    }

    private HttpRequest.Builder buildRequest(String path) {
        return HttpRequest.newBuilder(base.resolve(path)).timeout(requestTimeout)
                .header("User-Agent", "ELEPAY-Core/1.0")
                .header("Accept", "application/json");
    }

    private static boolean isNonJsonWafResponse(Response response) {
        if (response == null) return false;
        if (response.contentType() != null && response.contentType().toLowerCase(Locale.ROOT).contains("text/html")) {
            return true;
        }
        String trimmed = response.body() == null ? "" : response.body().trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        return lower.startsWith("<") || lower.contains("<html") || lower.contains("request rejected");
    }

    private Response send(HttpRequest request) throws Exception {
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = response.body()) {
            byte[] body = in.readNBytes(65537);
            if (body.length > 65536) throw new IllegalStateException("GhIPSS response too large");
            String contentType = response.headers().firstValue("Content-Type").orElse("");
            return new Response(response.statusCode(), new String(body, StandardCharsets.UTF_8), contentType);
        }
    }

    @Override
    public boolean callbacksAreAuthoritative() {
        return true;
    }

    @Override
    public Callback verifyCallback(Map<String, String> headers, String body) {
        String secret = credentials != null && credentials.webhookSecret() != null ? credentials.webhookSecret() : "";
        if (secret.isBlank()) {
            throw new InvalidCallbackException("GhIPSS webhook secret is not configured");
        }

        try {
            com.elepay.common.CallbackAuthenticity.verify(secret, headers, body, "x-ghipss-signature");
        } catch (IllegalArgumentException e) {
            throw new InvalidCallbackException(e.getMessage());
        }

        try {
            JsonNode root = json.readTree(body);
            String event = root.path("event").asString("payout.success");
            JsonNode data = root.path("data").isMissingNode() ? root : root.path("data");
            String reference = data.path("reference").asString();
            String status = data.path("status").asString();
            String rawAmount = data.path("amount").asString("").trim();
            if (rawAmount.isEmpty()) {
                throw new InvalidCallbackException("GhIPSS callback amount is missing");
            }
            long amount = new BigDecimal(rawAmount).movePointRight(2).longValueExact();
            if (amount <= 0) {
                throw new InvalidCallbackException("GhIPSS callback amount must be positive");
            }
            String currency = data.path("currency").asString("GHS");
            String railRef = data.path("railReference").asString("GIP-" + reference);

            Status outcome = switch (status.toUpperCase(Locale.ROOT)) {
                case "SUCCESSFUL", "COMPLETED", "00" -> Status.SUCCEEDED;
                case "FAILED", "DECLINED" -> Status.FAILED;
                default -> Status.PENDING;
            };

            Result result = new Result(outcome, railRef, amount, currency, flatFeePesewas(), null, "GhIPSS callback processed");
            return new Callback("ghipss:" + reference + ":" + status, event, "payout", reference, railRef, result);
        } catch (InvalidCallbackException e) {
            throw e;
        } catch (Exception e) {
            throw new InvalidCallbackException("Failed to parse GhIPSS callback payload: " + e.getMessage());
        }
    }
}
