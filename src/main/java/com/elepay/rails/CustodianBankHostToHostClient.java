package com.elepay.rails;

import com.elepay.common.OutboundUrlGuard;
import com.elepay.common.RuntimeMode;
import com.elepay.security.JdkTransportSecurityContextFactory;
import com.elepay.security.TransportSecurityContextFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Production host-to-host HTTP adapter for ELEPAY's contracted Custodian Bank Trust Account.
 *
 * <p>Opt-in only via {@code elepay.custodian.h2h.enabled=true}. Enforces:
 * <ul>
 *   <li>Strict HTTPS host allowlist configured explicitly via {@code elepay.custodian.h2h.allowed-hosts}
 *       plus {@link OutboundUrlGuard} SSRF checks (no commercial bank host is assumed or hardcoded).</li>
 *   <li>Zero hardcoded credentials — all secrets come from environment variables.</li>
 *   <li>HMAC-SHA256 request signing ({@code X-Custodian-Signature}) with timestamp and
 *       {@code X-Idempotency-Key} binding.</li>
 *   <li>Fail-closed timeout/408/409/429/5xx semantics: ambiguous network or HTTP outcomes always return
 *       {@link DisbursementStatus#UNKNOWN} so callers must reconcile via {@link #queryDisbursement}
 *       before any retry.</li>
 *   <li>Zero trust transport (FIX 7): mutual TLS 1.3 with a client key store and an explicit trust store
 *       ({@code elepay.custodian.h2h.tls.*}), optional SPKI pins, built through a pluggable
 *       {@link TransportSecurityContextFactory}. Required in production.</li>
 *   <li>Bank response authentication: every response must carry {@code X-Custodian-Timestamp} and
 *       {@code X-Custodian-Signature} = HMAC-SHA256 over
 *       {@code timestamp.status.method.path.idempotencyKey.rawBody} ({@link #signResponse}) under
 *       {@code elepay.custodian.h2h.response-signing-secret}, within a timestamp window. An unsigned, badly signed
 *       or stale response is never trusted: a disbursement becomes {@link DisbursementStatus#UNKNOWN}, a balance
 *       query fails. Production refuses to start without a response secret.</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(name = "elepay.custodian.h2h.enabled", havingValue = "true")
public class CustodianBankHostToHostClient implements CustodianBankGateway {

    private static final Logger log = LoggerFactory.getLogger(CustodianBankHostToHostClient.class);

    public record Credentials(
            String institutionCode,
            String trustAccountNumber,
            String apiKey,
            String signingSecret
    ) {
        public boolean isValid() {
            return notBlank(institutionCode)
                    && notBlank(trustAccountNumber)
                    && notBlank(apiKey)
                    && notBlank(signingSecret);
        }

        private static boolean notBlank(String s) {
            return s != null && !s.isBlank();
        }

        @Override
        public String toString() {
            return "CustodianCredentials[institution=" + institutionCode + ", redacted]";
        }
    }

    private final URI baseUri;
    private final Credentials credentials;
    private final ObjectMapper json;
    private final HttpClient client;
    private final OutboundUrlGuard urlGuard;
    private final ResponseVerifier responseVerifier;
    private Duration requestTimeout = Duration.ofSeconds(15);

    public static final String RESPONSE_TIMESTAMP_HEADER = "X-Custodian-Timestamp";
    public static final String RESPONSE_SIGNATURE_HEADER = "X-Custodian-Signature";

    /**
     * Verifies the bank's HMAC-SHA256 response signature (see {@link #signResponse}) and that its timestamp is
     * within {@code maxSkew} of now. A null verifier (development only) accepts unsigned responses.
     */
    public record ResponseVerifier(String secret, Duration maxSkew, Clock clock) {
        public ResponseVerifier {
            if (secret == null || secret.isBlank()) {
                throw new IllegalArgumentException("A response signing secret is required");
            }
            if (secret.getBytes(StandardCharsets.UTF_8).length < 32) {
                throw new IllegalArgumentException("elepay.custodian.h2h.response-signing-secret must be at least 32 bytes");
            }
            maxSkew = (maxSkew == null || maxSkew.isNegative() || maxSkew.isZero()) ? Duration.ofMinutes(5) : maxSkew;
            clock = clock == null ? Clock.systemUTC() : clock;
        }

        public ResponseVerifier(String secret) {
            this(secret, Duration.ofMinutes(5), Clock.systemUTC());
        }

        boolean verify(HttpResponse<String> resp, String method, String path, String idempotencyKey) {
            String ts = resp.headers().firstValue(RESPONSE_TIMESTAMP_HEADER).orElse("");
            String sig = resp.headers().firstValue(RESPONSE_SIGNATURE_HEADER).orElse("");
            if (ts.isBlank() || sig.isBlank() || !ts.matches("\\d{1,12}")) {
                return false;
            }
            long age = Math.abs(clock.instant().getEpochSecond() - Long.parseLong(ts));
            if (age > maxSkew.toSeconds()) {
                return false;
            }
            String expected = signResponse(ts, resp.statusCode(), method, path, idempotencyKey, resp.body(), secret);
            return MessageDigest.isEqual(
                    expected.getBytes(StandardCharsets.US_ASCII),
                    sig.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII));
        }

        @Override
        public String toString() {
            return "ResponseVerifier[maxSkew=" + maxSkew + ", secret redacted]";
        }
    }

    @Autowired(required = false)
    void setRequestTimeout(@Value("${elepay.custodian.h2h.request-timeout-seconds:15}") long requestTimeoutSeconds) {
        if (requestTimeoutSeconds > 0) this.requestTimeout = Duration.ofSeconds(requestTimeoutSeconds);
    }

    /**
     * Spring wiring: allowlisted HTTPS base URL, mutual TLS 1.3 from {@code elepay.custodian.h2h.tls.*} and response
     * signature verification. Production fails closed without mTLS material or a response signing secret.
     */
    @Autowired
    public CustodianBankHostToHostClient(
            ObjectMapper json,
            Environment env,
            OutboundUrlGuard urlGuard,
            ObjectProvider<TransportSecurityContextFactory> transportSecurity) {
        this(
                json,
                productionBase(env.getProperty("elepay.custodian.h2h.base-url", ""),
                        parseAllowedHosts(env.getProperty("elepay.custodian.h2h.allowed-hosts", ""))),
                new Credentials(
                        env.getProperty("elepay.custodian.h2h.institution-code", ""),
                        env.getProperty("elepay.custodian.h2h.trust-account-number", ""),
                        env.getProperty("elepay.custodian.h2h.api-key", ""),
                        env.getProperty("elepay.custodian.h2h.signing-secret", "")),
                buildHttpClient(
                        tlsMaterial(env, RuntimeMode.isProduction(env)),
                        transportSecurity == null ? null : transportSecurity.getIfUnique(),
                        Duration.ofSeconds(Math.max(1L, env.getProperty(
                                "elepay.custodian.h2h.connect-timeout-seconds", Long.class, 5L)))),
                urlGuard != null ? urlGuard : new OutboundUrlGuard(false, false),
                responseVerifier(env, RuntimeMode.isProduction(env)));
    }

    /** Reads {@code elepay.custodian.h2h.tls.*}; in production both stores are mandatory (mutual TLS). */
    static TransportSecurityContextFactory.ClientTlsMaterial tlsMaterial(Environment env, boolean production) {
        String p = "elepay.custodian.h2h.tls.";
        String keyStore = env.getProperty(p + "key-store-path", "").trim();
        String trustStore = env.getProperty(p + "trust-store-path", "").trim();
        if (production && (keyStore.isEmpty() || trustStore.isEmpty())) {
            throw new IllegalStateException("Custodian Bank H2H requires mutual TLS in production: set "
                    + p + "key-store-path and " + p + "trust-store-path");
        }
        if (keyStore.isEmpty() && trustStore.isEmpty()) {
            return null;
        }
        return new TransportSecurityContextFactory.ClientTlsMaterial(
                keyStore.isEmpty() ? null : Path.of(keyStore),
                env.getProperty(p + "key-store-password", "").toCharArray(),
                env.getProperty(p + "key-store-type", "PKCS12"),
                trustStore.isEmpty() ? null : Path.of(trustStore),
                env.getProperty(p + "trust-store-password", "").toCharArray(),
                env.getProperty(p + "trust-store-type", "PKCS12"),
                parsePins(env.getProperty(p + "spki-pins", "")));
    }

    static ResponseVerifier responseVerifier(Environment env, boolean production) {
        String secret = env.getProperty("elepay.custodian.h2h.response-signing-secret", "");
        if (secret.isBlank()) {
            if (production) {
                throw new IllegalStateException("elepay.custodian.h2h.response-signing-secret is required in production: "
                        + "Custodian Bank responses must be authenticated before a status is trusted");
            }
            log.warn("Custodian Bank H2H response signatures are NOT verified (no response-signing-secret; non-production)");
            return null;
        }
        long skew = env.getProperty("elepay.custodian.h2h.response-max-skew-seconds", Long.class, 300L);
        return new ResponseVerifier(secret, Duration.ofSeconds(Math.max(1L, skew)), Clock.systemUTC());
    }

    static Set<String> parsePins(String csv) {
        if (csv == null || csv.isBlank()) {
            return Set.of();
        }
        java.util.Set<String> pins = new java.util.LinkedHashSet<>();
        for (String part : csv.split(",")) {
            String pin = part.trim();
            if (pin.startsWith("sha256/")) {
                pin = pin.substring("sha256/".length());
            }
            if (!pin.isEmpty()) {
                byte[] raw;
                try {
                    raw = java.util.Base64.getDecoder().decode(pin);
                } catch (IllegalArgumentException e) {
                    throw new IllegalStateException("elepay.custodian.h2h.tls.spki-pins must be base64 SHA-256 digests", e);
                }
                if (raw.length != 32) {
                    throw new IllegalStateException("elepay.custodian.h2h.tls.spki-pins entries must be 32-byte SHA-256 digests");
                }
                pins.add(pin);
            }
        }
        return Set.copyOf(pins);
    }

    /**
     * An HTTP client with no redirects; with {@code material}, a TLS 1.3 context from {@code factory} (the JDK
     * implementation when null) presenting the client certificate and trusting only the configured trust store.
     */
    public static HttpClient buildHttpClient(
            TransportSecurityContextFactory.ClientTlsMaterial material,
            TransportSecurityContextFactory factory,
            Duration connectTimeout) {
        HttpClient.Builder b = HttpClient.newBuilder()
                .connectTimeout(connectTimeout == null ? Duration.ofSeconds(5) : connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER);
        if (material != null) {
            TransportSecurityContextFactory f = factory != null ? factory : new JdkTransportSecurityContextFactory();
            b.sslContext(f.clientContext(material)).sslParameters(f.clientParameters());
            log.info("Custodian Bank H2H transport: {} via {}", material.mutual() ? "mutual TLS" : "TLS", f.name());
        }
        return b.build();
    }

    public CustodianBankHostToHostClient(
            ObjectMapper json,
            String baseUrl,
            String allowedHostsCsv,
            String institutionCode,
            String trustAccountNumber,
            String apiKey,
            String signingSecret,
            OutboundUrlGuard urlGuard,
            long connectTimeoutSeconds
    ) {
        this(
                json,
                productionBase(baseUrl, parseAllowedHosts(allowedHostsCsv)),
                new Credentials(institutionCode, trustAccountNumber, apiKey, signingSecret),
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(Math.max(1L, connectTimeoutSeconds)))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build(),
                urlGuard != null ? urlGuard : new OutboundUrlGuard(false, false)
        );
    }

    public CustodianBankHostToHostClient(
            ObjectMapper json,
            String baseUrl,
            String allowedHostsCsv,
            String institutionCode,
            String trustAccountNumber,
            String apiKey,
            String signingSecret,
            OutboundUrlGuard urlGuard
    ) {
        this(json, baseUrl, allowedHostsCsv, institutionCode, trustAccountNumber, apiKey, signingSecret, urlGuard, 5L);
    }

    public CustodianBankHostToHostClient(
            ObjectMapper json,
            URI baseUri,
            Credentials credentials,
            HttpClient client
    ) {
        this(json, baseUri, credentials, client, null);
    }

    public CustodianBankHostToHostClient(
            ObjectMapper json,
            URI baseUri,
            Credentials credentials,
            HttpClient client,
            OutboundUrlGuard urlGuard
    ) {
        this(json, baseUri, credentials, client, urlGuard, null);
    }

    public CustodianBankHostToHostClient(
            ObjectMapper json,
            URI baseUri,
            Credentials credentials,
            HttpClient client,
            OutboundUrlGuard urlGuard,
            ResponseVerifier responseVerifier
    ) {
        this.responseVerifier = responseVerifier;
        this.json = Objects.requireNonNull(json, "json is required");
        this.baseUri = Objects.requireNonNull(baseUri, "baseUri is required");
        this.credentials = Objects.requireNonNull(credentials, "credentials is required");
        this.client = client != null
                ? client
                : HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(5))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
        this.urlGuard = urlGuard;
    }

    public static Set<String> parseAllowedHosts(String csv) {
        if (csv == null || csv.isBlank()) {
            return Set.of();
        }
        java.util.Set<String> hosts = new java.util.LinkedHashSet<>();
        for (String part : csv.split(",")) {
            String trimmed = part.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                hosts.add(trimmed);
            }
        }
        return Set.copyOf(hosts);
    }

    /**
     * Validates that the configured Custodian Bank URL is HTTPS on port 443/8443, targets an
     * explicitly configured custodian host in {@code allowedHosts}, and carries no userinfo,
     * base path, query string, or fragment. Fails closed if {@code allowedHosts} is empty.
     */
    public static URI productionBase(String url, Set<String> allowedHosts) {
        if (allowedHosts == null || allowedHosts.isEmpty()) {
            throw new IllegalArgumentException(
                    "elepay.custodian.h2h.allowed-hosts must be configured with your contracted Custodian Bank host(s)");
        }
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException(
                    "elepay.custodian.h2h.base-url is required when elepay.custodian.h2h.enabled=true");
        }
        URI u = URI.create(url.trim());
        int port = u.getPort();
        boolean validPort = port == -1 || port == 443 || port == 8443;
        boolean validPath = u.getPath() == null || u.getPath().isEmpty() || "/".equals(u.getPath());
        if (!"https".equalsIgnoreCase(u.getScheme())
                || u.getHost() == null
                || !allowedHosts.contains(u.getHost().toLowerCase(Locale.ROOT))
                || !validPort
                || !validPath
                || u.getUserInfo() != null
                || u.getQuery() != null
                || u.getFragment() != null) {
            throw new IllegalArgumentException(
                    "Custodian Bank base URL must be HTTPS to an allowlisted custodian host "
                            + allowedHosts + ", got: " + url);
        }
        String hostLower = u.getHost().toLowerCase(Locale.ROOT);
        if (isForbiddenHostLiteral(hostLower)) {
            throw new IllegalArgumentException(
                    "Custodian Bank base URL must not target loopback, private, link-local, or internal hosts: " + url);
        }
        return u;
    }

    private static boolean isForbiddenHostLiteral(String hostLower) {
        String stripped = (hostLower.startsWith("[") && hostLower.endsWith("]"))
                ? hostLower.substring(1, hostLower.length() - 1)
                : hostLower;
        if (stripped.equals("localhost")
                || stripped.endsWith(".localhost")
                || stripped.endsWith(".internal")
                || stripped.endsWith(".local")) {
            return true;
        }
        boolean looksLikeIpLiteral = stripped.contains(":")
                || stripped.matches("^(0x[0-9a-f]+|[0-9]+)(\\.(0x[0-9a-f]+|[0-9]+))*$");
        if (!looksLikeIpLiteral) {
            return false;
        }
        try {
            InetAddress addr = InetAddress.getByName(stripped);
            return !OutboundUrlGuard.isPublic(addr);
        } catch (Exception e) {
            return true;
        }
    }

    @Override
    public TrustBalanceSnapshot fetchTrustBalance(String trustAccountCode, String currency) {
        requireValidCredentials();
        String cur = (currency == null || currency.isBlank()) ? "GHS" : currency.trim().toUpperCase(Locale.ROOT);
        String path = "/v1/trust-accounts/"
                + URLEncoder.encode(credentials.trustAccountNumber(), StandardCharsets.UTF_8)
                + "/balance?currency=" + URLEncoder.encode(cur, StandardCharsets.UTF_8);

        HttpRequest req = signedRequest("GET", path, "", null);
        HttpResponse<String> resp = send(req, "fetchTrustBalance");
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException(
                    "Custodian Bank balance query failed with HTTP " + resp.statusCode());
        }
        if (!authentic(resp, "GET", path, null)) {
            throw new IllegalStateException("Custodian Bank balance response failed signature verification");
        }
        try {
            JsonNode root = json.readTree(resp.body());
            long available = root.path("availableBalancePesewas").asLong(-1L);
            long ledgerBal = root.path("ledgerBalancePesewas").asLong(available);
            if (available < 0 || ledgerBal < 0) {
                throw new IllegalStateException("Custodian Bank returned invalid negative/missing balance");
            }
            String asOfRaw = root.path("asOf").asText("");
            Instant asOf = asOfRaw.isBlank() ? Instant.now() : Instant.parse(asOfRaw);
            String stmtRef = root.path("statementReference").asText(null);
            return new TrustBalanceSnapshot(trustAccountCode, cur, available, ledgerBal, asOf, stmtRef);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to parse Custodian Bank balance response", e);
        }
    }

    @Override
    public DisbursementResponse initiateDisbursement(DisbursementInstruction instruction) {
        Objects.requireNonNull(instruction, "instruction is required");
        requireValidCredentials();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("idempotencyKey", instruction.idempotencyKey());
        payload.put("sourceTrustAccount", credentials.trustAccountNumber());
        payload.put("trustAccountCode", instruction.trustAccountCode());
        payload.put("amountPesewas", instruction.amountPesewas());
        payload.put("currency", instruction.currency());
        payload.put("destinationType", instruction.destinationType());
        payload.put("destinationBankOrNetwork", instruction.destinationBankOrNetwork());
        payload.put("destinationAccountNumber", instruction.destinationAccountNumber());
        payload.put("destinationAccountName", instruction.destinationAccountName());
        payload.put("purpose", instruction.purpose());
        payload.put("narration", instruction.narration());

        String body;
        try {
            body = json.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize disbursement instruction", e);
        }

        HttpRequest req = signedRequest("POST", "/v1/disbursements", body, instruction.idempotencyKey());
        try {
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            return parseDisbursementResponse(resp, false, "POST", "/v1/disbursements", instruction.idempotencyKey());
        } catch (HttpTimeoutException e) {
            log.warn("Custodian Bank disbursement timed out for key={}; returning UNKNOWN (fail-closed)",
                    instruction.idempotencyKey());
            return new DisbursementResponse(DisbursementStatus.UNKNOWN, null, "Custodian Bank request timed out");
        } catch (IOException e) {
            log.warn("Custodian Bank disbursement I/O error for key={}: {}; returning UNKNOWN (fail-closed)",
                    instruction.idempotencyKey(), e.getMessage());
            return new DisbursementResponse(DisbursementStatus.UNKNOWN, null, "Custodian Bank network error");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new DisbursementResponse(DisbursementStatus.UNKNOWN, null, "Custodian Bank request interrupted");
        }
    }

    @Override
    public DisbursementResponse queryDisbursement(String idempotencyKey, String bankReference) {
        requireValidCredentials();
        String lookup = (bankReference != null && !bankReference.isBlank()) ? bankReference : idempotencyKey;
        if (lookup == null || lookup.isBlank()) {
            throw new IllegalArgumentException("Either idempotencyKey or bankReference is required");
        }
        String path = "/v1/disbursements/" + URLEncoder.encode(lookup, StandardCharsets.UTF_8);
        HttpRequest req = signedRequest("GET", path, "", null);
        try {
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 404) {
                return new DisbursementResponse(DisbursementStatus.UNKNOWN, bankReference, "Disbursement not found yet");
            }
            return parseDisbursementResponse(resp, true, "GET", path, null);
        } catch (IOException e) {
            return new DisbursementResponse(DisbursementStatus.UNKNOWN, bankReference, "Custodian Bank status query failed");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new DisbursementResponse(DisbursementStatus.UNKNOWN, bankReference, "Custodian Bank status query interrupted");
        }
    }

    private DisbursementResponse parseDisbursementResponse(
            HttpResponse<String> resp, boolean isQuery, String method, String path, String idempotencyKey) {
        int code = resp.statusCode();
        // Ambiguous HTTP statuses (5xx, 408 Request Timeout, 409 Conflict, 429 Too Many Requests,
        // 401/403 auth/WAF errors, and ALL non-2xx on status queries) MUST fail closed to UNKNOWN
        // so funds are never released or double-disbursed.
        if (code >= 500 || code == 408 || code == 409 || code == 429 || code == 401 || code == 403) {
            return new DisbursementResponse(DisbursementStatus.UNKNOWN, null, "Custodian Bank HTTP " + code);
        }
        if (isQuery && (code < 200 || code >= 300)) {
            return new DisbursementResponse(DisbursementStatus.UNKNOWN, null, "Custodian Bank query HTTP " + code);
        }
        // Neither SETTLED nor REJECTED is trusted until the bank's signature over this exact response verifies.
        if (!authentic(resp, method, path, idempotencyKey)) {
            log.warn("Custodian Bank {} {} response failed signature verification (HTTP {}); returning UNKNOWN",
                    method, path.startsWith("/v1/disbursements/") ? "/v1/disbursements/{ref}" : path, code);
            return new DisbursementResponse(DisbursementStatus.UNKNOWN, null,
                    "Custodian Bank response signature missing, invalid or stale");
        }
        JsonNode root;
        try {
            root = (resp.body() == null || resp.body().isBlank()) ? null : json.readTree(resp.body());
        } catch (Exception e) {
            return new DisbursementResponse(DisbursementStatus.UNKNOWN, null, "Unparseable Custodian Bank response");
        }
        String bankRef = root == null ? null : root.path("bankReference").asText(null);
        String msg = root == null ? ("HTTP " + code) : root.path("message").asText("HTTP " + code);
        if (code == 400 || code == 422) {
            return new DisbursementResponse(DisbursementStatus.REJECTED, bankRef, msg);
        }
        if (code < 200 || code >= 300) {
            return new DisbursementResponse(DisbursementStatus.UNKNOWN, bankRef, msg);
        }
        String statusStr = root == null ? "" : root.path("status").asText("").trim().toUpperCase(Locale.ROOT);
        DisbursementStatus status = switch (statusStr) {
            case "SETTLED", "COMPLETED", "SUCCEEDED" -> DisbursementStatus.SETTLED;
            case "ACCEPTED", "PENDING", "PROCESSING" -> DisbursementStatus.ACCEPTED;
            case "REJECTED", "FAILED", "DECLINED" -> DisbursementStatus.REJECTED;
            default -> DisbursementStatus.UNKNOWN;
        };
        Long amountPesewas = parseOptionalAmount(root);
        String currency = parseOptionalCurrency(root);
        return new DisbursementResponse(status, bankRef, msg, amountPesewas, currency);
    }

    private static Long parseOptionalAmount(JsonNode root) {
        if (root == null) return null;
        JsonNode amtNode = root.get("amountPesewas");
        if (amtNode == null || amtNode.isNull()) return null;
        if (amtNode.isIntegralNumber()) {
            return amtNode.asLong();
        }
        if (amtNode.isTextual()) {
            String raw = amtNode.asText("").trim();
            if (!raw.isEmpty()) {
                try {
                    return Long.parseLong(raw);
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private static String parseOptionalCurrency(JsonNode root) {
        if (root == null) return null;
        JsonNode curNode = root.get("currency");
        if (curNode == null || curNode.isNull() || !curNode.isTextual()) return null;
        String c = curNode.asText("").trim().toUpperCase(Locale.ROOT);
        return c.isEmpty() ? null : c;
    }

    private HttpRequest signedRequest(String method, String path, String body, String idempotencyKey) {
        String base = baseUri.toString();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        String fullUrl = base + path;
        if (urlGuard != null) {
            urlGuard.validatePartnerEgress(fullUrl);
        }
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        String signature = sign(timestamp, method, path, idempotencyKey, body, credentials.signingSecret());
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(fullUrl))
                .timeout(requestTimeout)
                .header("Accept", "application/json")
                .header("X-Custodian-Institution", credentials.institutionCode())
                .header("X-Custodian-Api-Key", credentials.apiKey())
                .header("X-Custodian-Timestamp", timestamp)
                .header("X-Custodian-Signature", signature);
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            builder.header("X-Idempotency-Key", idempotencyKey);
        }
        if ("POST".equals(method)) {
            builder.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        } else {
            builder.GET();
        }
        return builder.build();
    }

    private HttpResponse<String> send(HttpRequest req, String op) {
        try {
            return client.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException("Custodian Bank " + op + " network error: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Custodian Bank " + op + " interrupted", e);
        }
    }

    private boolean authentic(HttpResponse<String> resp, String method, String path, String idempotencyKey) {
        return responseVerifier == null || responseVerifier.verify(resp, method, path, idempotencyKey);
    }

    /** Whether bank responses are signature-checked (always true in production). */
    public boolean verifiesResponses() {
        return responseVerifier != null;
    }

    private void requireValidCredentials() {
        if (!credentials.isValid()) {
            throw new IllegalStateException(
                    "Custodian Bank H2H credentials are incomplete; set institution-code, trust-account-number, api-key, and signing-secret");
        }
    }

    /** Deterministic HMAC-SHA256 request signature over {@code timestamp.method.path.idempotencyKey.body}. */
    public static String sign(String timestamp, String method, String path, String body, String secret) {
        return sign(timestamp, method, path, "", body, secret);
    }

    /** Deterministic HMAC-SHA256 request signature binding {@code X-Idempotency-Key}. */
    public static String sign(
            String timestamp,
            String method,
            String path,
            String idempotencyKey,
            String body,
            String secret
    ) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String idem = idempotencyKey == null ? "" : idempotencyKey;
            String canonical = timestamp + "." + method + "." + path + "." + idem + "." + (body == null ? "" : body);
            return HexFormat.of().formatHex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 signing failed", e);
        }
    }

    /**
     * HMAC-SHA256 (hex) the bank puts in {@code X-Custodian-Signature} on every response: over
     * {@code timestamp.status.method.path.idempotencyKey.rawBody}, mirroring the request scheme and binding the HTTP
     * status and the request it answers so a response cannot be replayed onto another request or status.
     */
    public static String signResponse(
            String timestamp,
            int status,
            String method,
            String path,
            String idempotencyKey,
            String body,
            String secret
    ) {
        return sign(timestamp, status + "." + method, path, idempotencyKey, body, secret);
    }
}
