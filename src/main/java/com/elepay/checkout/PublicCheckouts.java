package com.elepay.checkout;

import com.elepay.common.MomoNetworks;
import com.elepay.common.ApiException;
import com.elepay.common.Idempotency;
import com.elepay.common.References;
import com.elepay.common.qr.EmvcoQr;
import com.elepay.merchant.MerchantAccess;
import com.elepay.rails.RailTransactions;
import com.elepay.wallet.CustomerDirectory;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

/**
 * Customer checkout without an app. A checkout is identified by its short
 * receipt reference, so a customer who loses connectivity reopens the same
 * link and resumes: an in-flight rail payment is returned instead of charging
 * again.
 */
@RestController
class PublicCheckouts {
    private Set<String> momoNetworks = MomoNetworks.DEFAULTS;

    @org.springframework.beans.factory.annotation.Value(MomoNetworks.COLLECTION)
    void setMomoNetworks(String csv) {
        momoNetworks = MomoNetworks.parse(csv);
    }

    private static final int MAX_PAY_ATTEMPT_ENTRIES = 10_000;

    private static final class AttemptWindow {
        volatile long windowStartMs;
        final AtomicInteger count = new AtomicInteger(0);

        AttemptWindow(long windowStartMs) {
            this.windowStartMs = windowStartMs;
        }

        synchronized int incrementAndGet(long nowMs, long windowMs) {
            if (nowMs - windowStartMs >= windowMs) {
                windowStartMs = nowMs;
                count.set(0);
            }
            return count.incrementAndGet();
        }
    }

    private final CheckoutService checkouts;
    private final MerchantAccess merchants;
    private final RailTransactions rails;
    private final CustomerDirectory customers;
    private final Idempotency idempotency;
    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final com.elepay.common.FinancialTxRetry txRetry;
    private final Map<String, AttemptWindow> payAttempts = Collections.synchronizedMap(
            new LinkedHashMap<>(1024, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, AttemptWindow> eldest) {
                    return size() > MAX_PAY_ATTEMPT_ENTRIES;
                }
            });
    private final String publicBaseUrl;
    private final StoreCheckoutReturns returns;
    private final com.elepay.identity.KillSwitchService killSwitchService;
    private final long payAttemptWindowMs;
    private final int maxPayAttemptsPerWindow;

    @org.springframework.beans.factory.annotation.Autowired
    PublicCheckouts(CheckoutService checkouts, MerchantAccess merchants, RailTransactions rails,
                    CustomerDirectory customers, Idempotency idempotency, JdbcClient db, PlatformTransactionManager tm,
                    StoreCheckoutReturns returns,
                    @Value("${elepay.public-base-url}") String publicBaseUrl,
                    @org.springframework.beans.factory.annotation.Autowired(required = false) com.elepay.identity.KillSwitchService killSwitchService,
                    @Value("${elepay.checkout.pay-attempt-window-ms:60000}") long payAttemptWindowMs,
                    @Value("${elepay.checkout.max-pay-attempts-per-window:8}") int maxPayAttemptsPerWindow) {
        this.checkouts = checkouts;
        this.merchants = merchants;
        this.rails = rails;
        this.customers = customers;
        this.idempotency = idempotency;
        this.db = db;
        this.tx = new TransactionTemplate(tm);
        this.txRetry = new com.elepay.common.FinancialTxRetry(tm);
        this.publicBaseUrl = publicBaseUrl;
        this.returns = returns;
        this.killSwitchService = killSwitchService;
        this.payAttemptWindowMs = Math.max(1_000L, payAttemptWindowMs);
        this.maxPayAttemptsPerWindow = Math.max(1, maxPayAttemptsPerWindow);
    }

    record PublicLine(String merchant, String kind, String description, long amount) {}

    record MethodTotal(String method, long fee, long total) {}

    record PublicCheckout(String reference, String collector, String description, String status, String currency,
                          List<PublicLine> lines, long subtotal, List<MethodTotal> methods, List<String> momoNetworks, OffsetDateTime expiresAt,
                          OffsetDateTime paidAt, String supportReference,
                          @io.swagger.v3.oas.annotations.media.Schema(description = "Card payment requires the payer phone bound to this checkout; the phone itself is not returned.")
                          boolean cardPhoneRequired,
                          @io.swagger.v3.oas.annotations.media.Schema(description = "Optional buyer return to the exact order on a verified merchant domain. This URL does not assert payment status.")
                          String storeReturnUrl) {}

    record RailPay(@NotBlank @Pattern(regexp = "momo|card|ghqr|bank") String method, @Size(max = 40) String phone,
                   @Size(max = 20) String network, @Email @Size(max = 200) String email) {}

    record AmountRequest(@Positive Long amount, @Size(max = 200) String description) {}

    @GetMapping("/v1/public/checkouts/{reference}")
    public PublicCheckout view(@PathVariable String reference, jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        var c = checkouts.load(reference, false);
        boolean walletEnabled = killSwitchService == null || killSwitchService.isConsumerWalletEnabled();
        var availableNetworks = momoNetworks.stream().filter(n -> rails.available("charge", "momo", n)).toList();
        boolean cardPhoneRequired = db.sql("SELECT payer_phone IS NOT NULL FROM checkout WHERE id = :id")
                .param("id", c.id()).query(Boolean.class).single();
        List<MethodTotal> methods = List.of("wallet", "momo", "card", "ghqr", "bank").stream()
                .filter(m -> switch (m) {
                    case "wallet" -> walletEnabled;
                    case "card" -> rails.available("charge", "card", "card");
                    case "ghqr" -> rails.available("charge", "ghqr", null);
                    case "bank" -> !cardPhoneRequired && rails.available("charge", "bank", null);
                    default -> !availableNetworks.isEmpty();
                })
                .map(m -> {
            long fee = checkouts.customerFee(m, c.subtotal());
            return new MethodTotal(m, fee, c.subtotal() + fee);
        }).toList();
        return new PublicCheckout(c.reference(), c.collectorName(), c.description(), c.status(), com.elepay.ledger.Ledger.GHS,
                c.allocations().stream().map(a -> new PublicLine(a.merchantName(), a.kind(), a.description(), a.amount())).toList(),
                c.subtotal(), methods, availableNetworks, c.expiresAt(), c.paidAt(), c.reference(), cardPhoneRequired, returns.url(c.id()));
    }

    @GetMapping("/v1/public/checkouts/{reference}/status")
    public CheckoutService.PaymentResult status(@PathVariable String reference, jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        return checkouts.status(reference);
    }

    /** Fee quote for any amount and method, e.g. GH₵5 or GH₵10 purchases. */
    @GetMapping("/v1/public/fees/quote")
    public MethodTotal quote(@RequestParam long amount, @RequestParam String method) {
        if (amount <= 0) throw ApiException.badRequest("invalid_amount", "Amount must be positive");
        try {
            long fee = checkouts.customerFee(method, amount);
            return new MethodTotal(method, fee, Math.addExact(amount, fee));
        } catch (ArithmeticException overflow) {
            throw ApiException.badRequest("amount_too_large", "Amount exceeds maximum supported fee calculation");
        }
    }

    @PostMapping("/v1/public/checkouts/{reference}/pay")
    public CheckoutService.PaymentResult payWithRail(@PathVariable String reference,
                                                     @RequestHeader("Idempotency-Key") String key,
                                                     @RequestHeader(value = "X-Elepay-Channel", required = false) String channel,
                                                     @Valid @RequestBody RailPay request,
                                                     HttpServletRequest httpRequest,
                                                     jakarta.servlet.http.HttpServletResponse httpResponse) {
        httpResponse.setHeader("Cache-Control", "no-store");
        if ("bank".equals(request.method()) && (request.phone() != null || request.network() != null || request.email() != null)) {
            throw ApiException.badRequest("invalid_bank_transfer_fields",
                    "Bank transfer does not accept phone, network or email parameters");
        }
        String msisdn = null;
        if (request.method().equals("momo")) {
            msisdn = References.msisdn(request.phone());
            if (request.network() == null || !momoNetworks.contains(request.network())) {
                throw ApiException.badRequest("invalid_network", "Choose a network from " + String.join(", ", momoNetworks));
            }
        } else if (request.phone() != null && !request.phone().isBlank()) {
            msisdn = References.msisdn(request.phone());
        }
        String phone = msisdn;
        String caller = httpRequest.getRemoteAddr() == null ? "unknown" : httpRequest.getRemoteAddr();
        String payChannel = payChannel(channel);
        String rateLimitKey = reference + ":" + caller;
        var started = txRetry.execute(() -> idempotency.execute("checkout-pay:" + reference, key, request,
                CheckoutService.PaymentResult.class, () -> {
                    long nowMs = System.currentTimeMillis();
                    int attempts = payAttempts.computeIfAbsent(rateLimitKey, k -> new AttemptWindow(nowMs))
                            .incrementAndGet(nowMs, payAttemptWindowMs);
                    if (attempts > maxPayAttemptsPerWindow) {
                        throw new com.elepay.common.ApiException(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS,
                                "checkout_rate_limited", "Too many payment attempts for this checkout");
                    }
                    checkouts.noteChannel(reference, payChannel);
                    return checkouts.startRailPayment(reference, request.method(), phone,
                        request.network(), request.email(), publicBaseUrl + "/pay/" + reference);
                }));
        if (started != null && started.attemptId() != null) {
            UUID railTx = checkouts.railTxOf(started.attemptId());
            if (railTx != null) rails.submit(railTx); // no-op unless still 'created'
        }
        return checkouts.status(reference);
    }

    @PostMapping("/v1/checkouts/{reference}/pay/wallet")
    public CheckoutService.PaymentResult payWithWallet(@PathVariable String reference,
                                                       @RequestHeader("Idempotency-Key") String key,
                                                       @RequestHeader(value = "X-Elepay-Channel", required = false) String channel) {
        UUID customer = customers.currentCustomer();
        String payChannel = payChannel(channel);
        return txRetry.execute(() -> idempotency.execute("checkout-wallet:" + customer, key, Map.of("reference", reference),
                CheckoutService.PaymentResult.class, () -> {
                    checkouts.noteChannel(reference, payChannel);
                    return checkouts.payWithWallet(reference, customer);
                }));
    }

    /** App clients send MOBILE_APP. Anything else on this HTTP API is the web channel, not a GPS fix. */
    private static String payChannel(String header) {
        return "MOBILE_APP".equals(header) ? "MOBILE_APP" : "WEB";
    }

    // ---- links and merchant codes -----------------------------------------------------------

    @GetMapping("/v1/public/links/{slug}")
    public Map<String, Object> link(@PathVariable String slug) {
        record LinkRow(String title, Long amount, UUID merchant) {}
        var link = db.sql("SELECT title, amount, merchant_id FROM payment_link WHERE slug = :s AND active").param("s", slug)
                .query((rs, i) -> new LinkRow(rs.getString(1), (Long) rs.getObject(2), rs.getObject(3, UUID.class)))
                .optional().orElseThrow(() -> ApiException.notFound("Payment link not found"));
        var merchant = merchants.find(link.merchant()).filter(m -> m.status().equals("active"))
                .orElseThrow(() -> ApiException.notFound("Payment link not found"));
        return Map.of("title", link.title(), "amount", link.amount() == null ? "open" : link.amount(),
                "merchant", merchant.tradingName());
    }

    @PostMapping("/v1/public/links/{slug}/checkouts")
    public Map<String, String> checkoutFromLink(@PathVariable String slug,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody AmountRequest request) {
        record L(UUID id, UUID merchant, UUID branch, Long amount, String title) {}
        L link = db.sql("SELECT id, merchant_id, branch_id, amount, title FROM payment_link WHERE slug = :s AND active")
                .param("s", slug).query((rs, i) -> new L(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getObject(3, UUID.class), (Long) rs.getObject(4), rs.getString(5)))
                .optional().orElseThrow(() -> ApiException.notFound("Payment link not found"));
        long amount = link.amount() != null ? link.amount() : require(request.amount());
        var result = createPublicCheckout("checkout-public-link:" + link.id(), key, request, () ->
                new PublicCheckoutStart(checkouts.create(link.merchant(), link.branch(), link.id(),
                        List.of(new CheckoutService.AllocationRequest(link.merchant(), "sale", amount, link.title())),
                        link.title(), 60, "public:link:" + slug).reference()));
        return Map.of("reference", result.reference(), "payUrl", publicBaseUrl + "/pay/" + result.reference());
    }

    @PostMapping("/v1/public/merchant-codes/{code}/checkouts")
    public Map<String, String> checkoutFromCode(@PathVariable String code,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody AmountRequest request) {
        var merchant = merchants.findByCode(code).filter(m -> m.status().equals("active"))
                .orElseThrow(() -> ApiException.notFound("No active merchant uses this code"));
        long amount = require(request.amount());
        var result = createPublicCheckout("checkout-public-code:" + merchant.id(), key, request, () ->
                new PublicCheckoutStart(checkouts.create(merchant.id(), null, null,
                        List.of(new CheckoutService.AllocationRequest(merchant.id(), "sale", amount, request.description())),
                        request.description(), 30, "public:code:" + code).reference()));
        return Map.of("reference", result.reference(), "merchant", merchant.tradingName(),
                "payUrl", publicBaseUrl + "/pay/" + result.reference());
    }

    record PublicCheckoutStart(String reference) {}

    private PublicCheckoutStart createPublicCheckout(String scope, String key, AmountRequest request,
            java.util.function.Supplier<PublicCheckoutStart> create) {
        // Existing integrations may omit the header; browser and retry-capable clients send it.
        if (key == null) return create.get();
        return txRetry.execute(() -> idempotency.execute(scope, key, request, PublicCheckoutStart.class, create));
    }

    record QrDecodeRequest(String payload, String qr, String qrPayload) {
        public String resolvePayload() {
            if (payload != null && !payload.isBlank()) return payload;
            if (qrPayload != null && !qrPayload.isBlank()) return qrPayload;
            if (qr != null && !qr.isBlank()) return qr;
            return "";
        }
    }

    @PostMapping("/v1/public/qr/decode")
    public EmvcoQr.Decoded decodeQr(@RequestBody(required = false) QrDecodeRequest request) {
        String raw = request != null ? request.resolvePayload() : "";
        if (raw.isBlank()) {
            throw ApiException.badRequest("missing_payload", "QR payload string is required");
        }
        return EmvcoQr.decode(raw);
    }

    private static long require(Long amount) {
        if (amount == null || amount <= 0) throw ApiException.badRequest("amount_required", "Enter an amount");
        return amount;
    }
}
