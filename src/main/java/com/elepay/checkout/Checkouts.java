package com.elepay.checkout;

import static com.elepay.merchant.MerchantAccess.Permission.*;

import com.elepay.common.ApiException;
import com.elepay.common.Idempotency;
import com.elepay.common.References;
import com.elepay.common.qr.EmvcoQr;
import com.elepay.identity.Actor;
import com.elepay.merchant.MerchantAccess;
import com.elepay.rails.RailTransactions;
import com.elepay.security.DualControl;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

/** Merchant-facing checkout, payment link, refund and report APIs. Every route enforces merchant scope. */
@RestController
@RequestMapping("/v1/merchants/{merchantId}")
class Checkouts {
    private final CheckoutService checkouts;
    private final MerchantAccess access;
    private final Idempotency idempotency;
    private final RailTransactions rails;
    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final com.elepay.common.FinancialTxRetry txRetry;
    private final DualControl dualControl;
    private final String publicBaseUrl;
    private final StoreCheckoutReturns returns;

    Checkouts(CheckoutService checkouts, MerchantAccess access, Idempotency idempotency, RailTransactions rails,
              JdbcClient db, PlatformTransactionManager tm, DualControl dualControl, StoreCheckoutReturns returns,
              @Value("${elepay.public-base-url}") String publicBaseUrl) {
        this.checkouts = checkouts;
        this.access = access;
        this.idempotency = idempotency;
        this.rails = rails;
        this.db = db;
        this.tx = new TransactionTemplate(tm);
        this.txRetry = new com.elepay.common.FinancialTxRetry(tm);
        this.dualControl = dualControl;
        this.returns = returns;
        this.publicBaseUrl = publicBaseUrl;
    }

    record AllocationInput(UUID merchantId, @Pattern(regexp = "sale|delivery") String kind,
                           @Positive long amount, @Size(max = 200) String description,
                           @Size(max = 64) String category,
                           @Min(0) @Max(10000) Integer reserveBps,
                           @Size(max = 64) String releaseCondition, @Size(max = 128) String externalSellerId) {
        UUID recipient(UUID marketplace, MerchantAccess access) {
            if ((merchantId == null) == (externalSellerId == null))
                throw ApiException.badRequest("invalid_recipient", "Provide either merchantId or externalSellerId");
            if (merchantId != null) return merchantId;
            return access.externalSeller(marketplace, externalSellerId);
        }
    }

    record CreateCheckout(@Positive Long amount, @Size(max = MAX) List<@Valid AllocationInput> allocations,
                          @Size(max = 500) String description, UUID branchId,
                          @Min(1) Integer expiresInMinutes,
                          @Size(max = 100) @Pattern(regexp = "[A-Za-z0-9._:-]+") String orderReference,
                          @Size(max = 40) String payerPhone) {
        // Request-size guard only. The business limit is elepay.checkout.max-allocations, enforced by the service.
        static final int MAX = 1000;
    }

    record CheckoutCreated(String reference, String orderReference, String status, long subtotal, String payUrl,
                           OffsetDateTime expiresAt) {}

    record RefundRequest(@Positive long amount, @NotBlank @Size(max = 500) String reason) {}

    record ReserveReleaseRequest(@Positive long amount, @Size(max = 500) String reason) {}

    record LinkRequest(@NotBlank @Size(max = 100) String title, @Positive Long amount, UUID branchId) {}

    record Link(UUID id, String slug, String title, Long amount, UUID branchId, boolean active, String url) {}

    /**
     * One allocation. {@code fee} is ELEPAY's fee; {@code commission} and {@code processingFee} are the
     * marketplace's take from its commission grid; {@code net} is what the seller receives.
     */
    record Line(String reference, int line, String kind, String description, String category, long amount,
                long fee, long commission, long processingFee, long net, long refunded, long disputed, long pending,
                long settled, String status, String method, OffsetDateTime paidAt, OffsetDateTime deliveredAt,
                String collector, long reserveAmount, long reserveReleased) {}

    record DeliveryRequest(List<@Min(0) Integer> lines) {}

    record FeeRuleInput(@NotBlank @Size(max = 64) String category, @Min(0) @Max(5000) int commissionBps,
                        @PositiveOrZero long commissionMin, @PositiveOrZero long processingFee,
                        @Min(0) @Max(10000) Integer reserveBps) {}

    record FeeScheduleInput(@Min(1) @Max(60) Integer deliveryConfirmDays,
                            @Min(0) @Max(10000) Integer reserveBps,
                            String changeReason,
                            @Size(max = 500) List<@Valid FeeRuleInput> rules) {}

    record CheckoutSummary(String reference, String status, long subtotal, String method, Long totalPaid,
                           UUID branchId, OffsetDateTime createdAt, OffsetDateTime paidAt, List<Line> lines, String currency) {}

    // ---- checkouts --------------------------------------------------------------------------

    @PostMapping("/checkouts")
    @Transactional
    public CheckoutCreated create(@PathVariable UUID merchantId, @RequestHeader("Idempotency-Key") String key,
                                  @Valid @RequestBody CreateCheckout request) {
        var a = access.require(merchantId, COLLECT);
        UUID branch = branchFor(a, request.branchId());
        String idempotencyScope = branch == null
                ? "checkout-create:" + merchantId
                : "checkout-create:" + merchantId + ":branch:" + branch;
        return idempotency.execute(idempotencyScope, key, request, CheckoutCreated.class, () -> {
            List<CheckoutService.AllocationRequest> allocations;
            if (request.allocations() == null || request.allocations().isEmpty()) {
                if (request.amount() == null) throw ApiException.badRequest("amount_required", "Provide an amount or allocations");
                allocations = List.of(new CheckoutService.AllocationRequest(merchantId, "sale", request.amount(), null));
            } else {
                if (request.amount() != null) throw ApiException.badRequest("ambiguous_amount", "Provide either amount or allocations");
                allocations = request.allocations().stream().map(x -> new CheckoutService.AllocationRequest(
                        x.recipient(merchantId, access), x.kind(), x.amount(), x.description(), x.category(),
                        x.reserveBps(), x.releaseCondition())).toList();
            }
            var c = checkouts.create(merchantId, branch, null, allocations, request.description(),
                    request.expiresInMinutes() == null ? 60 : request.expiresInMinutes(), a.actor().subject(),
                    request.orderReference());
            if (request.payerPhone() != null && !request.payerPhone().isBlank()) {
                db.sql("UPDATE checkout SET payer_phone = :p WHERE reference = :r")
                        .param("p", References.msisdn(request.payerPhone())).param("r", c.reference()).update();
            }
            returns.bind(merchantId, c.id(), request.orderReference());
            return new CheckoutCreated(c.reference(), request.orderReference(), c.status(), c.subtotal(),
                    publicBaseUrl + "/pay/" + c.reference(), c.expiresAt());
        });
    }

    /** Platform order lookup by the platform's own order reference. */
    @GetMapping("/orders/{orderReference}")
    @Transactional(readOnly = true)
    public CheckoutSummary byOrder(@PathVariable UUID merchantId, @PathVariable String orderReference,
                                   jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        var a = access.require(merchantId, VIEW);
        UUID id = db.sql("SELECT id FROM checkout WHERE collector_id = :m AND order_reference = :o")
                .param("m", merchantId).param("o", orderReference).query(UUID.class).optional()
                .orElseThrow(() -> ApiException.notFound("Order not found"));
        var c = checkouts.load(id, false);
        if (a.branchScoped() && !a.branchId().equals(c.branchId())) throw ApiException.notFound("Order not found");
        return summary(c, null);
    }

    /** Cancels an unpaid order. A payment in flight must finish or fail first. */
    @PostMapping("/checkouts/{reference}/cancel")
    public CheckoutSummary cancel(@PathVariable UUID merchantId, @PathVariable String reference) {
        var a = access.require(merchantId, COLLECT);
        return summary(checkouts.cancel(merchantId, a.branchId(), reference, a.actor().subject()), null);
    }

    private UUID branchFor(MerchantAccess.Access a, UUID requested) {
        if (a.branchScoped()) {
            if (requested != null && !requested.equals(a.branchId())) throw ApiException.forbidden("Cashiers collect for their own branch");
            return a.branchId();
        }
        if (requested != null && !access.branchBelongs(a.merchantId(), requested)) {
            throw ApiException.badRequest("unknown_branch", "Branch not found");
        }
        return requested;
    }

    /** Checkouts this merchant collected. Cashiers see their branch only. */
    @GetMapping("/checkouts")
    @Transactional(readOnly = true)
    public List<CheckoutSummary> collected(@PathVariable UUID merchantId, @RequestParam(defaultValue = "50") int limit) {
        var a = access.require(merchantId, VIEW);
        List<UUID> ids = db.sql("""
                SELECT id FROM checkout WHERE collector_id = :m AND (CAST(:branch AS uuid) IS NULL OR branch_id = CAST(:branch AS uuid))
                ORDER BY created_at DESC LIMIT :limit""")
                .param("m", merchantId).param("branch", a.branchId()).param("limit", Math.max(1, Math.min(limit, 200)))
                .query(UUID.class).list();
        return ids.stream().map(id -> summary(checkouts.load(id, false), null)).toList();
    }

    @GetMapping("/checkouts/{reference}")
    @Transactional(readOnly = true)
    public CheckoutSummary one(@PathVariable UUID merchantId, @PathVariable String reference) {
        var a = access.require(merchantId, VIEW);
        var c = checkouts.load(reference, false);
        if (c.collectorId().equals(merchantId) && (!a.branchScoped() || a.branchId().equals(c.branchId()))) {
            return summary(c, null);
        }
        if (!a.branchScoped() && c.allocations().stream().anyMatch(x -> x.merchantId().equals(merchantId))) {
            return summary(c, merchantId); // A seller sees only its own allocations.
        }
        throw ApiException.notFound("Checkout not found");
    }

    private CheckoutSummary summary(CheckoutService.Checkout c, UUID onlyMerchant) {
        List<Line> lines = c.allocations().stream()
                .filter(x -> onlyMerchant == null || x.merchantId().equals(onlyMerchant))
                .map(x -> line(c, x)).toList();
        boolean full = onlyMerchant == null;
        return new CheckoutSummary(c.reference(), c.status(), full ? c.subtotal() : lines.stream().mapToLong(Line::amount).sum(),
                c.paymentMethod(), full ? c.totalPaid() : null, full ? c.branchId() : null, c.createdAt(), c.paidAt(), lines,
                c.currency() == null ? null : c.currency().trim());
    }

    private static Line line(CheckoutService.Checkout c, CheckoutService.Allocation x) {
        return new Line(c.reference(), x.line(), x.kind(), x.description(), x.category(), x.amount(),
                x.merchantFee(), x.commission(), x.processingFee(), x.net(), x.refunded(), x.disputed(),
                x.pendingAmount(), x.settledAmount(), x.status(c.status()), c.paymentMethod(), c.paidAt(),
                x.deliveredAt(), c.collectorName(), x.reserveAmount(), x.reserveReleased());
    }

    /** Allocations paid to this merchant across all collectors (its own sales ledger). */
    @GetMapping("/transactions")
    @Transactional(readOnly = true)
    public List<Line> transactions(@PathVariable UUID merchantId, @RequestParam(defaultValue = "100") int limit) {
        var a = access.require(merchantId, VIEW);
        record Ref(UUID checkout, int line) {}
        List<Ref> refs = db.sql("""
                SELECT a.checkout_id, a.line FROM checkout_allocation a JOIN checkout c ON c.id = a.checkout_id
                WHERE a.merchant_id = :m AND c.status IN ('paid', 'processing')
                  AND (CAST(:branch AS uuid) IS NULL OR (c.collector_id = :m AND c.branch_id = CAST(:branch AS uuid)))
                ORDER BY c.created_at DESC, a.line LIMIT :limit""")
                .param("m", merchantId).param("branch", a.branchId()).param("limit", Math.max(1, Math.min(limit, 500)))
                .query((rs, i) -> new Ref(rs.getObject(1, UUID.class), rs.getInt(2))).list();
        return refs.stream().map(r -> {
            var c = checkouts.load(r.checkout(), false);
            return line(c, c.allocations().stream().filter(x -> x.line() == r.line()).findFirst().orElseThrow());
        }).toList();
    }

    record CurrencyTotals(String currency, long lines, long sales, long refunded, long elepayFees,
                          long marketplaceFees, long net) {}

    record TransactionSummary(LocalDate fromDate, LocalDate toDate, List<CurrencyTotals> totals) {}

    /**
     * Totals of the allocations paid to this merchant between two dates, inclusive, by payment date in UTC
     * (Ghana time). Unlike {@link #transactions}, this is not limited to the latest rows, so a period total is
     * never silently short. Amounts stay grouped by checkout currency.
     */
    @GetMapping("/transactions/summary")
    @Transactional(readOnly = true)
    public TransactionSummary transactionSummary(@PathVariable UUID merchantId, @RequestParam LocalDate from,
                                                 @RequestParam LocalDate to) {
        var a = access.require(merchantId, VIEW);
        if (from.isAfter(to)) {
            throw ApiException.badRequest("date_range_invalid", "The start date must be on or before the end date");
        }
        if (ChronoUnit.DAYS.between(from, to) > 366) {
            throw ApiException.badRequest("date_range_too_long", "Choose a date range of one year or less");
        }
        List<CurrencyTotals> totals = db.sql("""
                SELECT trim(c.currency) AS currency, count(*) AS lines,
                       sum(a.amount) AS sales, sum(a.refunded) AS refunded,
                       sum(a.merchant_fee - a.refunded_fee) AS elepay_fees,
                       sum(a.commission + a.processing_fee - a.refunded_platform_fee) AS marketplace_fees
                FROM checkout_allocation a JOIN checkout c ON c.id = a.checkout_id
                WHERE a.merchant_id = :m AND c.status IN ('paid', 'processing')
                  AND c.paid_at >= :since AND c.paid_at < :until
                  AND (CAST(:branch AS uuid) IS NULL OR (c.collector_id = :m AND c.branch_id = CAST(:branch AS uuid)))
                GROUP BY trim(c.currency) ORDER BY trim(c.currency)""")
                .param("m", merchantId).param("branch", a.branchId())
                .param("since", from.atStartOfDay().atOffset(ZoneOffset.UTC))
                .param("until", to.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC))
                .query((rs, i) -> {
                    long sales = rs.getLong("sales"), refunded = rs.getLong("refunded");
                    long elepayFees = rs.getLong("elepay_fees"), marketplaceFees = rs.getLong("marketplace_fees");
                    return new CurrencyTotals(rs.getString("currency"), rs.getLong("lines"), sales, refunded,
                            elepayFees, marketplaceFees, sales - refunded - elepayFees - marketplaceFees);
                }).list();
        return new TransactionSummary(from, to, totals);
    }

    // ---- delivery ---------------------------------------------------------------------------

    /**
     * The marketplace confirms delivery of some or all held lines. Lines whose seller has no settlement
     * delay are released at once; the rest settle when their delay passes.
     */
    @PostMapping("/checkouts/{reference}/deliveries")
    public CheckoutSummary delivered(@PathVariable UUID merchantId, @PathVariable String reference,
                                     @Valid @RequestBody(required = false) DeliveryRequest request) {
        var a = access.require(merchantId, COLLECT);
        if (a.branchScoped()) {
            var existing = checkouts.load(reference, false);
            if (!existing.collectorId().equals(merchantId) || !a.branchId().equals(existing.branchId())) {
                throw ApiException.notFound("Checkout not found");
            }
        }
        var c = checkouts.confirmDelivery(merchantId, reference, request == null ? null : request.lines(),
                a.actor().subject());
        checkouts.settleDue(false, null, c.id());
        return summary(checkouts.load(c.id(), false), null);
    }

    // ---- marketplace commission grid ---------------------------------------------------------

    @GetMapping("/fee-schedule")
    @Transactional(readOnly = true)
    public CheckoutService.FeeSchedule feeSchedule(@PathVariable UUID merchantId) {
        access.require(merchantId, VIEW);
        return checkouts.feeSchedule(merchantId);
    }

    /** Replaces the marketplace's commission grid (category '*' is the default rule). */
    @PutMapping("/fee-schedule")
    public CheckoutService.FeeSchedule saveFeeSchedule(@PathVariable UUID merchantId,
                                                       @Valid @RequestBody FeeScheduleInput request) {
        var a = access.require(merchantId, MANAGE);
        a.actor().requireUser();
        List<CheckoutService.FeeRule> rules = request.rules() == null ? List.of() : request.rules().stream()
                .map(r -> new CheckoutService.FeeRule(r.category(), r.commissionBps(), r.commissionMin(), r.processingFee(),
                        r.reserveBps() != null ? r.reserveBps() : 0))
                .toList();
        return checkouts.saveFeeSchedule(merchantId,
                request.deliveryConfirmDays() == null ? checkouts.defaultDeliveryConfirmDays() : request.deliveryConfirmDays(),
                request.reserveBps() != null ? request.reserveBps() : 0,
                rules, request.changeReason(), a.actor().subject());
    }

    /** Releases retained merchant reserves (finance ops only, idempotent, dual-controlled when enforced). */
    @PostMapping("/checkouts/{reference}/allocations/{line}/release-reserve")
    public CheckoutService.ReserveRelease releaseReserve(@PathVariable UUID merchantId,
                                                         @PathVariable String reference,
                                                         @PathVariable int line,
                                                         @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                                         @Valid @RequestBody ReserveReleaseRequest request) {
        var actor = com.elepay.identity.Actor.current();
        actor.requireFinance();
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("missing_idempotency_key", "Idempotency-Key header is required");
        }
        Map<String, Object> proposalPayload = new java.util.LinkedHashMap<>();
        proposalPayload.put("reference", reference);
        proposalPayload.put("line", line);
        proposalPayload.put("amount", request.amount());
        if (request.reason() != null) proposalPayload.put("reason", request.reason());
        proposalPayload.put("idempotencyKey", key);
        dualControl.hold("ESCROW_RELEASE", "checkout_allocation", reference + ":" + line,
                merchantId, proposalPayload, request.reason(), actor);
        return txRetry.execute(() -> idempotency.execute("reserve-release:" + merchantId, key,
                Map.of("reference", reference, "line", line, "request", request), CheckoutService.ReserveRelease.class,
                () -> checkouts.releaseReserve(merchantId, reference, line, request.amount(), request.reason(), actor.subject(), key)));
    }

    // ---- refunds ----------------------------------------------------------------------------

    @PostMapping("/checkouts/{reference}/reset-payment")
    @Transactional
    public Map<String, String> resetPayment(@PathVariable UUID merchantId, @PathVariable String reference) {
        access.require(merchantId, MANAGE);
        checkouts.resetProcessing(merchantId, reference);
        return Map.of("status", "open");
    }

    @PostMapping("/checkouts/{reference}/allocations/{line}/refunds")
    public CheckoutService.Refund refund(@PathVariable UUID merchantId, @PathVariable String reference,
                                         @PathVariable int line, @RequestHeader("Idempotency-Key") String key,
                                         @Valid @RequestBody RefundRequest request) {
        var a = access.require(merchantId, REFUND);
        var refund = txRetry.execute(() -> idempotency.execute("refund:" + merchantId, key,
                Map.of("reference", reference, "line", line, "request", request), CheckoutService.Refund.class,
                () -> checkouts.refund(a, reference, line, request.amount(), request.reason(), key)));
        if (refund != null && refund.status().equals("pending")) {
            UUID railTx = checkouts.pendingRefundRailTx(refund.id());
            if (railTx != null) rails.submit(railTx);
        }
        return refund;
    }

    @PostMapping("/refunds/{refundId}/retry")
    public Map<String, Object> retryRefund(@PathVariable UUID merchantId, @PathVariable UUID refundId,
                                           @RequestHeader("Idempotency-Key") String key) {
        var a = access.require(merchantId, REFUND);
        boolean belongsToMerchant = Boolean.TRUE.equals(db.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM refund r
                    JOIN checkout c ON c.id = r.checkout_id
                    JOIN checkout_allocation al ON al.checkout_id = r.checkout_id AND al.line = r.line
                    WHERE r.id = :rid AND (al.merchant_id = :m OR c.collector_id = :m)
                )""")
                .param("rid", refundId).param("m", merchantId).query(Boolean.class).single());
        if (!belongsToMerchant) {
            throw ApiException.notFound("Refund not found");
        }
        UUID railTx = txRetry.execute(() -> idempotency.execute("refund-retry:" + merchantId, key,
                Map.of("refundId", refundId.toString()), UUID.class,
                () -> checkouts.retryFailedRailRefund(refundId, a.actor().subject())));
        if (railTx != null) {
            rails.submit(railTx);
        }
        String status = db.sql("SELECT status FROM refund WHERE id = :id").param("id", refundId).query(String.class).single();
        return Map.of("refundId", refundId.toString(), "railTxId", String.valueOf(railTx), "status", status);
    }

    @GetMapping("/refunds")
    @Transactional(readOnly = true)
    public List<Map<String, Object>> refunds(@PathVariable UUID merchantId) {
        access.require(merchantId, FINANCE_VIEW);
        return db.sql("""
                SELECT r.id, r.reference, c.reference AS checkout, r.line, r.amount, r.fee_returned,
                       r.platform_fee_returned, r.destination, r.status, r.reason, r.created_at,
                       trim(c.currency) AS currency
                FROM refund r JOIN checkout c ON c.id = r.checkout_id
                JOIN checkout_allocation a ON a.checkout_id = r.checkout_id AND a.line = r.line
                WHERE a.merchant_id = :m OR c.collector_id = :m ORDER BY r.created_at DESC LIMIT 200""")
                .param("m", merchantId).query().listOfRows();
    }

    @GetMapping("/settlements")
    @Transactional(readOnly = true)
    public List<CheckoutService.SettlementBatch> settlements(@PathVariable UUID merchantId) {
        access.require(merchantId, FINANCE_VIEW);
        return checkouts.merchantSettlements(merchantId);
    }

    @GetMapping("/disputes")
    @Transactional(readOnly = true)
    public List<CheckoutService.Dispute> disputes(@PathVariable UUID merchantId) {
        access.require(merchantId, FINANCE_VIEW);
        return db.sql("""
                SELECT d.id FROM dispute d JOIN checkout_allocation a ON a.checkout_id = d.checkout_id AND a.line = d.line
                WHERE a.merchant_id = :m ORDER BY d.created_at DESC""").param("m", merchantId)
                .query(UUID.class).list().stream().map(checkouts::dispute).toList();
    }

    // ---- payment links and QR ----------------------------------------------------------------

    @PostMapping("/payment-links")
    @Transactional
    public Link createLink(@PathVariable UUID merchantId, @Valid @RequestBody LinkRequest request) {
        var a = access.require(merchantId, COLLECT);
        UUID branch = branchFor(a, request.branchId());
        UUID id = UUID.randomUUID();
        String slug = References.next("L").substring(2).toLowerCase();
        db.sql("INSERT INTO payment_link (id, merchant_id, branch_id, slug, title, amount) VALUES (:id, :m, :b, :s, :t, :a)")
                .param("id", id).param("m", merchantId).param("b", branch).param("s", slug).param("t", request.title())
                .param("a", request.amount()).update();
        return new Link(id, slug, request.title(), request.amount(), branch, true, publicBaseUrl + "/pay/l/" + slug);
    }

    @GetMapping("/payment-links")
    @Transactional(readOnly = true)
    public List<Link> links(@PathVariable UUID merchantId) {
        var a = access.require(merchantId, VIEW);
        return db.sql("""
                SELECT id, slug, title, amount, branch_id, active FROM payment_link
                WHERE merchant_id = :m AND (CAST(:branch AS uuid) IS NULL OR branch_id = CAST(:branch AS uuid))
                ORDER BY created_at DESC""")
                .param("m", merchantId).param("branch", a.branchId())
                .query((rs, i) -> new Link(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        (Long) rs.getObject(4), rs.getObject(5, UUID.class), rs.getBoolean(6),
                        publicBaseUrl + "/pay/l/" + rs.getString(2))).list();
    }

    /** QR payload for a payment link or the merchant code; clients render it as a QR image. */
    @GetMapping("/qr")
    @Transactional(readOnly = true)
    public Map<String, String> qr(@PathVariable UUID merchantId, @RequestParam(required = false) String link) {
        access.require(merchantId, VIEW);
        var merchant = access.find(merchantId).orElseThrow();
        String url = link != null ? publicBaseUrl + "/pay/l/" + link : publicBaseUrl + "/pay/m/" + merchant.merchantCode();
        String qrPayload = EmvcoQr.builder()
                .pointOfInitiation(link != null ? EmvcoQr.POINT_DYNAMIC : EmvcoQr.POINT_STATIC)
                .merchantId(merchant.id().toString())
                .merchantCode(merchant.merchantCode())
                .merchantName(merchant.tradingName())
                .merchantCity("Accra")
                .countryCode("GH")
                .currency(EmvcoQr.DEFAULT_CURRENCY_GHS)
                .reference(link)
                .build();
        return Map.of(
                "payload", url,
                "qrPayload", qrPayload,
                "merchantCode", merchant.merchantCode(),
                "merchantName", merchant.tradingName()
        );
    }
}
