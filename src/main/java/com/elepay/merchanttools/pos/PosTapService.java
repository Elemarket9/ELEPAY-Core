package com.elepay.merchanttools.pos;

import com.elepay.checkout.PosCheckoutGateway;
import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.common.PaymentCustody;
import com.elepay.common.PlatformSettings;
import com.elepay.common.SecretProtector;
import com.elepay.common.SettingValues;
import com.elepay.merchant.MerchantAccess;
import com.elepay.merchanttools.PosSettings;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HexFormat;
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
 * ELEPAY checkout, where they approve it with mobile money, wallet or any other enabled method.
 *
 * <p>A plain tag is a web address and is not a secret or a credential. Reading (or copying) it only ever lets
 * someone open the bill the till is showing at that moment and pay it. A signed tag (NTAG 424 DNA) also proves each
 * tap is fresh and came from that tag, so a copied address or a replayed tap opens nothing. No card data is involved; contactless
 * cards go through {@link PosNfcPaymentService}. A tap never moves money by itself: the customer approves on
 * the checkout page, and the order is marked paid only from the ledger-backed checkout.
 */
@Service
public class PosTapService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final java.util.regex.Pattern TAG_TOKEN = java.util.regex.Pattern.compile("[A-Za-z0-9_-]{22}");
    /** How long one signed tap keeps waiting for, or reopening, its bill. */
    private static final int PASS_SECONDS = 180;
    private static final String SIGNED_PLACEHOLDERS = "?u=00000000000000&c=000000&m=0000000000000000";

    private final JdbcClient db;
    private final PosOrderService orders;
    private final PosTerminalService terminals;
    private final PosCheckoutGateway checkout;
    private final PosTenderPolicy tenderPolicy;
    private final PaymentCustody custody;
    private final MerchantAccess merchants;
    private final Audit audit;
    private final SecretProtector secrets;
    private SettingValues settings = SettingValues.DEFAULTS;
    private final boolean signedRequired;

    public PosTapService(JdbcClient db, PosOrderService orders, PosTerminalService terminals,
                         PosCheckoutGateway checkout, PosTenderPolicy tenderPolicy, PaymentCustody custody,
                         MerchantAccess merchants, Audit audit, SecretProtector secrets,
                         org.springframework.core.env.Environment environment) {
        this.db = db;
        this.orders = orders;
        this.terminals = terminals;
        this.checkout = checkout;
        this.tenderPolicy = tenderPolicy;
        this.custody = custody;
        this.merchants = merchants;
        this.audit = audit;
        this.secrets = secrets;
        this.signedRequired = com.elepay.common.RuntimeMode.isProduction(environment);
    }

    @Autowired(required = false)
    void setPlatformSettings(PlatformSettings platformSettings) {
        this.settings = platformSettings;
    }

    /**
     * The tag of one till. {@code url} is what gets written on the tag; null when the till has no tag. For a signed
     * tag it ends in zeros that the tag replaces on every tap, and {@code signingKey} is returned only once, when
     * the tag is issued.
     */
    public record TapPoint(UUID terminalId, boolean active, boolean signed, String url, String signingKey,
                           OffsetDateTime createdAt, OffsetDateTime lastTappedAt, boolean signedRequired) {}

    /** What the customer's phone sends: the signed part of the address, or the pass from an earlier signed tap. */
    public record TapProof(String uid, String counter, String mac, UUID pass) {}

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

    /** {@code pass} is set only while a signed tap waits for a bill; the phone sends it back to keep looking. */
    public record TapResult(TapState state, String merchant, String reference, UUID pass) {}

    private record PointRow(UUID id, UUID merchantId, UUID terminalId, String tagToken, OffsetDateTime createdAt,
                            OffsetDateTime lastTappedAt, String signingKey, String tagUid, Integer lastCounter) {}

    private record PassRow(UUID id, UUID tapSessionId) {}

    private record SessionRow(UUID id, String checkoutRef) {}

    // ---- the tag ------------------------------------------------------------------------------

    public TapPoint tapPoint(UUID terminalId) {
        return activePoint(terminalId, false).map(this::view)
                .orElseGet(() -> new TapPoint(terminalId, false, false, null, null, null, null, signedRequired));
    }

    /** Issues a new tag address for the till. Any earlier tag of this till stops working at once. */
    @Transactional
    public TapPoint issue(UUID terminalId, boolean signed, String actor) {
        requireSignedTag(signedRequired, signed);
        var terminal = lockTerminal(terminalId);
        requireActive(terminal);
        revokeActive(terminalId);
        byte[] token = new byte[16];
        RANDOM.nextBytes(token);
        UUID id = UUID.randomUUID();
        String key = null;
        if (signed) {
            byte[] raw = new byte[16];
            RANDOM.nextBytes(raw);
            key = HexFormat.of().withUpperCase().formatHex(raw);
        }
        db.sql("""
                INSERT INTO pos_tap_point (id, merchant_id, terminal_id, tag_token, signing_key, created_by)
                VALUES (:id, :m, :t, :token, :key, :by)""")
                .param("id", id).param("key", signed ? secrets.wrapSecret(key, keyContext(id)) : null).param("m", terminal.merchantId()).param("t", terminalId)
                .param("token", Base64.getUrlEncoder().withoutPadding().encodeToString(token))
                .param("by", actor).update();
        audit.record(actor, "pos.tap_point_issued", "pos_terminal:" + terminalId,
                Map.of("merchantId", terminal.merchantId().toString(), "signed", signed));
        TapPoint p = tapPoint(terminalId);
        return new TapPoint(p.terminalId(), p.active(), p.signed(), p.url(), key, p.createdAt(), p.lastTappedAt(), signedRequired);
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

    static void requireSignedTag(boolean required, boolean signed) {
        if (required && !signed) {
            throw ApiException.conflict("signed_tap_tag_required",
                    "Replace the till tag with a signed tag or use the checkout QR.");
        }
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
        requireSignedTag(signedRequired, point.signingKey() != null);
        var alreadyShown = db.sql("""
                SELECT expires_at FROM pos_tap_session
                WHERE tap_point_id = :p AND order_id = :o AND split_key IS NOT DISTINCT FROM :split
                  AND checkout_ref = :ref AND status = 'READY' AND expires_at > now()""")
                .param("p", point.id()).param("o", orderId).param("split", split)
                .param("ref", bill.checkoutRef()).query(OffsetDateTime.class).optional();
        if (alreadyShown.isPresent()) {
            return new TapSession(orderId, terminalId, bill.checkoutRef(), bill.payUrl(), bill.amountPesewas(),
                    alreadyShown.get());
        }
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
    public TapResult tap(String token, TapProof proof) {
        if (token == null || !TAG_TOKEN.matcher(token).matches()) throw unknownTag();
        PointRow point = db.sql("""
                SELECT p.id, p.merchant_id, p.terminal_id, p.tag_token, p.created_at, p.last_tapped_at,
                       p.signing_key, p.tag_uid, p.last_counter
                FROM pos_tap_point p JOIN pos_terminal t ON t.id = p.terminal_id
                WHERE p.tag_token = :token AND p.status = 'ACTIVE' AND t.status = 'ACTIVE'
                FOR UPDATE OF p""")
                .param("token", token).query(PointRow.class).optional()
                .orElseThrow(PosTapService::unknownTag);
        requireSignedTag(signedRequired, point.signingKey() != null);
        var merchant = merchants.find(point.merchantId()).filter(m -> "active".equals(m.status()))
                .orElseThrow(PosTapService::unknownTag);
        if (!tenderPolicy.elepayPaymentsEnabled() || !custody.isCustodial(point.merchantId())) {
            return new TapResult(TapState.UNAVAILABLE, merchant.tradingName(), null, null);
        }
        PassRow pass = point.signingKey() == null ? null : acceptSignedTap(point, proof);
        boolean freshTap = pass == null || proof.pass() == null;
        if (freshTap) {
            db.sql("UPDATE pos_tap_point SET last_tapped_at = now() WHERE id = :id")
                    .param("id", point.id()).update();
        }
        Optional<SessionRow> session = db.sql("""
                SELECT id, checkout_ref FROM pos_tap_session
                WHERE tap_point_id = :p AND status = 'READY' AND expires_at > now()""")
                .param("p", point.id()).query(SessionRow.class).optional()
                .filter(s -> checkout.isPayable(s.checkoutRef()));
        if (pass != null && pass.tapSessionId() != null
                && !session.map(SessionRow::id).filter(pass.tapSessionId()::equals).isPresent()) {
            throw tapAgain(); // this tap already opened its bill; the next customer's bill needs a new tap
        }
        if (session.isEmpty()) {
            return new TapResult(TapState.WAITING, merchant.tradingName(), null, pass == null ? null : pass.id());
        }
        if (pass == null || pass.tapSessionId() == null) {
            if (pass != null) {
                db.sql("UPDATE pos_tap_pass SET tap_session_id = :s WHERE id = :id")
                        .param("s", session.get().id()).param("id", pass.id()).update();
            }
            db.sql("""
                    UPDATE pos_tap_session SET tap_count = tap_count + 1, first_tapped_at = COALESCE(first_tapped_at, now())
                    WHERE id = :id""").param("id", session.get().id()).update();
        }
        return new TapResult(TapState.READY, merchant.tradingName(), session.get().checkoutRef(),
                pass == null ? null : pass.id());
    }

    /**
     * Accepts a fresh signed tap once, or the pass an earlier one was given. The tag row is already locked by
     * {@link #tap}, so two phones replaying the same tap cannot both pass the counter check.
     */
    private PassRow acceptSignedTap(PointRow point, TapProof proof) {
        if (proof == null) throw tapAgain();
        if (proof.pass() != null) {
            return db.sql("SELECT id, tap_session_id FROM pos_tap_pass WHERE id = :id AND tap_point_id = :p AND expires_at > now()")
                    .param("id", proof.pass()).param("p", point.id()).query(PassRow.class).optional()
                    .orElseThrow(PosTapService::tapAgain);
        }
        byte[] key = HexFormat.of().parseHex(secrets.unwrapSecret(point.signingKey(), keyContext(point.id())));
        if (!TapTagSignature.isValid(key, proof.uid(), proof.counter(), proof.mac())) throw tapAgain();
        String uid = proof.uid().toUpperCase(java.util.Locale.ROOT);
        int counter = TapTagSignature.counter(proof.counter());
        if ((point.tagUid() != null && !point.tagUid().equals(uid))
                || (point.lastCounter() != null && counter <= point.lastCounter())) {
            throw tapAgain();
        }
        db.sql("UPDATE pos_tap_point SET tag_uid = :uid, last_counter = :c WHERE id = :id")
                .param("uid", uid).param("c", counter).param("id", point.id()).update();
        db.sql("DELETE FROM pos_tap_pass WHERE tap_point_id = :p AND expires_at < now()").param("p", point.id()).update();
        UUID pass = UUID.randomUUID();
        db.sql("INSERT INTO pos_tap_pass (id, tap_point_id, expires_at) VALUES (:id, :p, now() + make_interval(secs => :ttl))")
                .param("id", pass).param("p", point.id()).param("ttl", PASS_SECONDS).update();
        return new PassRow(pass, null);
    }

    /** One answer for a missing, forged, copied or replayed signature, so a probe learns nothing from it. */
    private static ApiException tapAgain() {
        return ApiException.conflict("tap_again", "Tap your phone on the tag again to see your bill.");
    }

    private static String keyContext(UUID tapPointId) {
        return "pos_tap_point:" + tapPointId;
    }

    private static ApiException unknownTag() {
        return ApiException.notFound("This tap tag is not in use. Ask the cashier for another way to pay.");
    }

    // ---- helpers ------------------------------------------------------------------------------

    private TapPoint view(PointRow p) {
        boolean signed = p.signingKey() != null;
        return new TapPoint(p.terminalId(), true, signed,
                signedRequired && !signed ? null : checkout.tapUrl(p.tagToken()) + (signed ? SIGNED_PLACEHOLDERS : ""),
                null, p.createdAt(), p.lastTappedAt(), signedRequired);
    }

    private Optional<PointRow> activePoint(UUID terminalId, boolean lock) {
        return db.sql("""
                SELECT id, merchant_id, terminal_id, tag_token, created_at, last_tapped_at,
                       signing_key, tag_uid, last_counter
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
