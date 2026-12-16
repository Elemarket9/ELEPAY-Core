package com.elepay.merchanttools.pos;

import com.elepay.checkout.PosCheckoutGateway;
import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.common.PaymentCustody;
import com.elepay.common.PlatformSettings;
import com.elepay.common.SettingValues;
import com.elepay.merchant.MerchantAccess;
import com.elepay.merchanttools.PosSettings;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Tap to pay by phone: the customer taps their own phone on the till's NFC tag and the till's live bill opens in
 * ELEPAY checkout, where they approve it with MoMo, wallet or any other enabled method.
 *
 * <p>The tag is a plain web address and is not a secret or a credential. Reading (or copying) it only ever lets
 * someone open the bill the till is showing at that moment and pay it. No card data is involved; contactless
 * cards go through {@link PosNfcPaymentService}. A tap never moves money by itself: the customer approves on
 * the checkout page, and the order is marked paid only from the ledger-backed checkout.
 */
@Service
public class PosTapService {
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcClient db;
    private final PosOrderService orders;
    private final PosTerminalService terminals;
    private final PosCheckoutGateway checkout;
    private final PosTenderPolicy tenderPolicy;
    private final PaymentCustody custody;
    private final MerchantAccess merchants;
    private final Audit audit;
    private SettingValues settings = SettingValues.DEFAULTS;

    public PosTapService(JdbcClient db, PosOrderService orders, PosTerminalService terminals,
                         PosCheckoutGateway checkout, PosTenderPolicy tenderPolicy, PaymentCustody custody,
                         MerchantAccess merchants, Audit audit) {
        this.db = db;
        this.orders = orders;
        this.terminals = terminals;
        this.checkout = checkout;
        this.tenderPolicy = tenderPolicy;
        this.custody = custody;
        this.merchants = merchants;
        this.audit = audit;
    }

    @Autowired(required = false)
    void setPlatformSettings(PlatformSettings platformSettings) {
        this.settings = platformSettings;
    }

    /** The tag of one till. {@code url} is what gets written on the tag; null when the till has no tag. */
    public record TapPoint(UUID terminalId, boolean active, String url, OffsetDateTime createdAt,
                           OffsetDateTime lastTappedAt) {}

    /** A bill the till is showing to the next phone that taps. */
    public record TapSession(UUID orderId, UUID terminalId, String checkoutRef, String payUrl, long amountPesewas,
                             OffsetDateTime expiresAt) {}

    /** What the till shows while it waits: whether the window is open and whether a phone has tapped yet. */
    public record TapStatus(UUID orderId, boolean waiting, boolean tapped, OffsetDateTime expiresAt) {}

    public enum TapState {
        /** A bill is ready; {@code reference} opens it in checkout. */
        READY,
        /** The tag is fine but the till is not showing a bill right now. */
        WAITING,
        /** ELEPAY payments are switched off for this till. */
        UNAVAILABLE
    }

    public record TapResult(TapState state, String merchant, String reference) {}

    private record PointRow(UUID id, UUID merchantId, UUID terminalId, String tagToken, OffsetDateTime createdAt,
                            OffsetDateTime lastTappedAt) {}

    private record SessionRow(UUID id, String checkoutRef) {}

    // ---- the tag ------------------------------------------------------------------------------

    public TapPoint tapPoint(UUID terminalId) {
        return activePoint(terminalId, false).map(this::view)
                .orElseGet(() -> new TapPoint(terminalId, false, null, null, null));
    }

    /** Issues a new tag address for the till. Any earlier tag of this till stops working at once. */
    @Transactional
    public TapPoint issue(UUID terminalId, String actor) {
        var terminal = lockTerminal(terminalId);
        requireActive(terminal);
        revokeActive(terminalId);
        byte[] token = new byte[16];
        RANDOM.nextBytes(token);
        db.sql("""
                INSERT INTO pos_tap_point (id, merchant_id, terminal_id, tag_token, created_by)
                VALUES (:id, :m, :t, :token, :by)""")
                .param("id", UUID.randomUUID()).param("m", terminal.merchantId()).param("t", terminalId)
                .param("token", Base64.getUrlEncoder().withoutPadding().encodeToString(token))
                .param("by", actor).update();
        audit.record(actor, "pos.tap_point_issued", "pos_terminal:" + terminalId,
                Map.of("merchantId", terminal.merchantId().toString()));
        return tapPoint(terminalId);
    }

    /** Switches the till's tag off, for example when it is lost, damaged or tampered with. */
    @Transactional
    public TapPoint revoke(UUID terminalId, String actor) {
        lockTerminal(terminalId);
        if (revokeActive(terminalId) > 0) {
            audit.record(actor, "pos.tap_point_revoked", "pos_terminal:" + terminalId, Map.of());
        }
        return tapPoint(terminalId);
    }

    // ---- the till -----------------------------------------------------------------------------

    /**
     * Shows the order's outstanding bill to the next phone that taps this till. It opens (or reuses) the order's
     * ELEPAY checkout, so a tap, a QR scan and a retry all pay the same checkout and can never charge twice.
     */
    @Transactional
    public TapSession start(UUID orderId, UUID terminalId, String splitKey, String actor) {
        var order = orders.getOrder(orderId).orElseThrow(() -> ApiException.notFound("Order not found"));
        var terminal = terminals.getTerminal(terminalId).orElseThrow(() -> ApiException.notFound("Terminal not found"));
        if (!terminal.merchantId().equals(order.merchantId())
                || !Objects.equals(terminal.branchId(), order.branchId())) {
            throw ApiException.notFound("Terminal not found in order branch");
        }
        requireActive(terminal);
        String split = splitKey == null || splitKey.isBlank() ? null : splitKey.trim();

        orders.releaseLapsedCheckout(orderId, split, actor);
        var bill = orders.initiateTender(orderId,
                new PosOrderService.TenderRequest(TenderType.WALLET, null, split, null, null, null, null), actor);
        if ("paid".equals(bill.paymentStatus())) {
            throw ApiException.conflict("order_paid", "This bill is already paid");
        }

        PointRow point = activePoint(terminalId, true).orElseThrow(() -> ApiException.conflict("tap_tag_missing",
                "This till has no tap tag yet. A manager can set one up from the till's Tap tag button."));
        db.sql("UPDATE pos_tap_session SET status = 'REPLACED' WHERE tap_point_id = :p AND status = 'READY'")
                .param("p", point.id()).update();
        OffsetDateTime expiresAt = db.sql("""
                INSERT INTO pos_tap_session (id, tap_point_id, order_id, split_key, checkout_ref, armed_by, expires_at)
                VALUES (:id, :p, :o, :split, :ref, :by, now() + make_interval(secs => :ttl))
                RETURNING expires_at""")
                .param("id", UUID.randomUUID()).param("p", point.id()).param("o", orderId).param("split", split)
                .param("ref", bill.checkoutRef()).param("by", actor)
                .param("ttl", (int) settings.getLong(PosSettings.TAP_WINDOW_SECONDS))
                .query(OffsetDateTime.class).single();
        return new TapSession(orderId, terminalId, bill.checkoutRef(), bill.payUrl(), bill.amountPesewas(), expiresAt);
    }

    public TapStatus status(UUID orderId) {
        return db.sql("""
                SELECT s.order_id, s.status = 'READY' AND s.expires_at > now() AS waiting,
                       s.first_tapped_at IS NOT NULL AS tapped, s.expires_at
                FROM pos_tap_session s WHERE s.order_id = :o ORDER BY s.created_at DESC LIMIT 1""")
                .param("o", orderId)
                .query((rs, i) -> new TapStatus(rs.getObject(1, UUID.class), rs.getBoolean(2), rs.getBoolean(3),
                        rs.getObject(4, OffsetDateTime.class)))
                .optional().orElseGet(() -> new TapStatus(orderId, false, false, null));
    }

    // ---- the customer's phone -----------------------------------------------------------------

    /** A phone tapped the tag: returns the bill the till is showing now, if any. Moves no money. */
    @Transactional
    public TapResult tap(String token) {
        PointRow point = db.sql("""
                UPDATE pos_tap_point p SET last_tapped_at = now()
                FROM pos_terminal t
                WHERE p.tag_token = :token AND p.status = 'ACTIVE' AND t.id = p.terminal_id AND t.status = 'ACTIVE'
                RETURNING p.id, p.merchant_id, p.terminal_id, p.tag_token, p.created_at, p.last_tapped_at""")
                .param("token", token).query(PointRow.class).optional()
                .orElseThrow(PosTapService::unknownTag);
        var merchant = merchants.find(point.merchantId()).filter(m -> "active".equals(m.status()))
                .orElseThrow(PosTapService::unknownTag);
        if (!tenderPolicy.elepayPaymentsEnabled() || !custody.isCustodial(point.merchantId())) {
            return new TapResult(TapState.UNAVAILABLE, merchant.tradingName(), null);
        }
        Optional<SessionRow> session = db.sql("""
                SELECT id, checkout_ref FROM pos_tap_session
                WHERE tap_point_id = :p AND status = 'READY' AND expires_at > now()""")
                .param("p", point.id()).query(SessionRow.class).optional()
                .filter(s -> checkout.isPayable(s.checkoutRef()));
        if (session.isEmpty()) {
            return new TapResult(TapState.WAITING, merchant.tradingName(), null);
        }
        db.sql("""
                UPDATE pos_tap_session SET tap_count = tap_count + 1, first_tapped_at = COALESCE(first_tapped_at, now())
                WHERE id = :id""").param("id", session.get().id()).update();
        return new TapResult(TapState.READY, merchant.tradingName(), session.get().checkoutRef());
    }

    private static ApiException unknownTag() {
        return ApiException.notFound("This tap tag is not in use. Ask the cashier for another way to pay.");
    }

    // ---- helpers ------------------------------------------------------------------------------

    private TapPoint view(PointRow p) {
        return new TapPoint(p.terminalId(), true, checkout.tapUrl(p.tagToken()), p.createdAt(), p.lastTappedAt());
    }

    private Optional<PointRow> activePoint(UUID terminalId, boolean lock) {
        return db.sql("""
                SELECT id, merchant_id, terminal_id, tag_token, created_at, last_tapped_at
                FROM pos_tap_point WHERE terminal_id = :t AND status = 'ACTIVE'""" + (lock ? " FOR UPDATE" : ""))
                .param("t", terminalId).query(PointRow.class).optional();
    }

    private PosTerminalService.PosTerminal lockTerminal(UUID terminalId) {
        db.sql("SELECT id FROM pos_terminal WHERE id = :t FOR UPDATE").param("t", terminalId)
                .query(UUID.class).optional();
        return terminals.getTerminal(terminalId).orElseThrow(() -> ApiException.notFound("Terminal not found"));
    }

    private int revokeActive(UUID terminalId) {
        return db.sql("UPDATE pos_tap_point SET status = 'REVOKED', revoked_at = now() WHERE terminal_id = :t AND status = 'ACTIVE'")
                .param("t", terminalId).update();
    }

    private static void requireActive(PosTerminalService.PosTerminal terminal) {
        if (!"ACTIVE".equalsIgnoreCase(terminal.status())) {
            throw ApiException.conflict("terminal_not_active", "Pair this till before using tap to pay");
        }
    }
}
