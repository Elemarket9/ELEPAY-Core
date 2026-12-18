package com.elepay.rails;

import com.elepay.common.ApiException;
import com.elepay.common.FinancialTxRetry;
import com.elepay.common.OpsQueue;
import com.elepay.common.References;
import com.elepay.identity.KillSwitchService;
import com.elepay.ledger.Ledger;
import com.elepay.rails.PaymentRail.Result;
import com.elepay.rails.PaymentRail.Status;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * Lifecycle of every external money movement.
 *
 * <ol>
 * <li>{@link #create} records the intent with a unique ELEPAY reference inside the
 *     caller's business transaction (status {@code created}).</li>
 * <li>{@link #submit} calls the rail after that transaction commits. A
 *     transaction is submitted at most once; a crash or timeout leaves it
 *     {@code created}/{@code unknown} for recovery by query.</li>
 * <li>{@link #apply} moves the state machine under a row lock. Terminal states are
 *     final; contradictory or mismatched results go to the operations queue.
 *     Success and failure are published synchronously so listeners post to the
 *     ledger in the same transaction.</li>
 * </ol>
 */
@Service
public class RailTransactions {
    private static final Logger log = LoggerFactory.getLogger(RailTransactions.class);
    private static final int DEFAULT_MAX_UNKNOWN_CHECKS = 8;
    private static final ZoneId ACCRA_ZONE = ZoneId.of("Africa/Accra");

    private final JdbcClient db;
    private final ObjectMapper json;
    private final RailRegistry rails;
    private final ApplicationEventPublisher events;
    private final OpsQueue ops;
    private final Ledger ledger;
    private final TransactionTemplate tx;
    private final FinancialTxRetry txRetry;
    private final boolean recoveryEnabled;
    private final CustodianBankBackstopService custodianBackstop;
    private final KillSwitchService killSwitch;
    private final TemporaryBankTransfers temporaryBank;
    private com.elepay.common.ScheduledJobLock jobLock;
    private PayoutMerchantResolver payouts;
    private int maxUnknownChecks = DEFAULT_MAX_UNKNOWN_CHECKS;

    @Autowired(required = false)
    void setMaxUnknownChecks(@Value("${elepay.rails.max-unknown-checks:8}") int maxUnknownChecks) {
        if (maxUnknownChecks > 0) this.maxUnknownChecks = maxUnknownChecks;
    }

    private NetworkHealthDetector health;

    @Autowired(required = false)
    void setHealth(NetworkHealthDetector health) {
        this.health = health;
    }

    /**
     * The off switch follows the kind of payment, not the name of the connection: a route may carry mobile money or
     * cards over a connection with any name, and switching that kind off must stop it all the same.
     */
    private boolean switchedOn(String direction, String channel, String rail) {
        if (killSwitch == null) return true;
        String kind = channel == null ? "" : channel.toLowerCase(Locale.ROOT);
        return killSwitch.isRailAllowed(direction, PaymentRoutes.CHANNELS.contains(kind) ? kind : rail);
    }

    @Autowired(required = false)
    void setJobLock(com.elepay.common.ScheduledJobLock jobLock) {
        this.jobLock = jobLock;
    }

    @Autowired(required = false)
    void setPayouts(@org.springframework.context.annotation.Lazy PayoutMerchantResolver payouts) {
        this.payouts = payouts;
    }

    RailTransactions(JdbcClient db, ObjectMapper json, RailRegistry rails, ApplicationEventPublisher events,
                         OpsQueue ops, Ledger ledger, PlatformTransactionManager tm,
                         boolean recoveryEnabled,
                         CustodianBankBackstopService custodianBackstop) {
        this(db, json, rails, events, ops, ledger, tm, recoveryEnabled, custodianBackstop, null);
    }

    @Autowired
    RailTransactions(JdbcClient db, ObjectMapper json, RailRegistry rails, ApplicationEventPublisher events,
                         OpsQueue ops, Ledger ledger, PlatformTransactionManager tm,
                         @Value("${elepay.rails.recovery-enabled:true}") boolean recoveryEnabled,
                         @Autowired(required = false) CustodianBankBackstopService custodianBackstop,
                         @Autowired(required = false) KillSwitchService killSwitch) {
        this.db = db;
        this.json = json;
        this.rails = rails;
        this.events = events;
        this.ops = ops;
        this.ledger = ledger;
        this.tx = new TransactionTemplate(tm);
        this.txRetry = new FinancialTxRetry(tm);
        this.recoveryEnabled = recoveryEnabled;
        this.custodianBackstop = custodianBackstop;
        this.killSwitch = killSwitch;
        this.temporaryBank = new TemporaryBankTransfers(db, ops, ledger);
    }

    public record RailTx(UUID id, String rail, String direction, String reference, String purpose,
                             UUID purposeId, long amount, String currency, String channel, String msisdn,
                             String status, String railReference, String redirectUrl, String failureReason,
                             String request, OffsetDateTime createdAt) {}

    public record BankInstructions(String bankName, String accountName, String accountNumber, OffsetDateTime expiresAt,
                                   @io.swagger.v3.oas.annotations.media.Schema(description = "Optional validated payment QR issued for this exact bank assignment", maxLength = 512)
                                   String qrPayload) {
        public BankInstructions(String bankName, String accountName, String accountNumber, OffsetDateTime expiresAt) {
            this(bankName, accountName, accountNumber, expiresAt, null);
        }
    }

    public Optional<BankInstructions> bankInstructions(UUID railTx) {
        return temporaryBank.instructions(railTx);
    }

    public boolean bankTransferNeedsReview(UUID railTx) {
        return temporaryBank.needsReview(railTx);
    }

    public boolean bankInstructionWindowEnded(UUID railTx) {
        return temporaryBank.windowEnded(railTx);
    }

    public record Request(String channel, String msisdn, String network, String email, String customerName,
                          String description, String returnUrl, String accountName, String accountNumber,
                          String type, String originalReference, String originalRailReference) {
        public static Request momo(String msisdn, String network, String description) {
            return new Request("momo", msisdn, network, null, null, description, null, null, null, null, null, null);
        }
    }

    public String defaultRail() {
        return rails.defaultName();
    }

    public boolean available(String direction, String channel, String network) {
        try {
            String rail = rails.select(direction, channel, network);
            return switchedOn(direction, channel, rail);
        }
        catch (ApiException unavailable) { return false; }
    }

    /** For the public status page: working, disrupted, unavailable (switched off) or not_set_up. Names no connection. */
    public String serviceState(String channel, String network) {
        try {
            String rail = rails.select("charge", channel, network);
            if (!switchedOn("charge", channel, rail)) return "unavailable";
            return health == null || health.isRailHealthyForRouting(rail) ? "working" : "disrupted";
        } catch (ApiException none) {
            return "momo".equals(channel) ? "unavailable" : "not_set_up";
        }
    }

    /**
     * True when {@link #create} would accept a refund of {@code original} over its own rail right now. Callers
     * inside a transaction they must not lose (for example a rail event listener) check this first, because a
     * refusal thrown out of {@code create} marks the surrounding transaction rollback-only.
     */
    public boolean canRefund(RailTx original) {
        try {
            if (killSwitch != null && !killSwitch.isRailAllowed("refund", original.rail())) return false;
            Request request = refundRequestFor(original, "");
            return rails.get(original.rail()).supports("refund", request.channel(), request.network());
        } catch (ApiException unavailable) {
            return false;
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public RailTx create(String rail, String direction, String purpose, UUID purposeId, long amount,
                             Request request) {
        if (TemporaryBankTransfers.isBankCharge(direction, request.channel())) {
            throw ApiException.badRequest("checkout_required", "Temporary bank accounts require a checkout expiry");
        }
        return recordIntent(rail, direction, purpose, purposeId, amount, request);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public RailTx createTemporaryBankCharge(UUID attempt, long amount, OffsetDateTime expiresAt) {
        OffsetDateTime expiry = java.util.Objects.requireNonNull(expiresAt).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        if (!expiry.isAfter(OffsetDateTime.now())) {
            throw ApiException.conflict("checkout_expired", "This checkout has expired");
        }
        var request = new Request("bank", null, null, null, null, null, null, null, null, null, null, null);
        RailTx charge = recordIntent(defaultRail(), "charge", "checkout", attempt, amount, request);
        temporaryBank.create(charge, expiry);
        return charge;
    }

    private RailTx recordIntent(String rail, String direction, String purpose, UUID purposeId, long amount,
                                Request request) {
        if (!"refund".equals(direction)) rail = rails.select(direction, request.channel(), request.network());
        if (!switchedOn(direction, request.channel(), rail)) {
            // Switched off from the admin dashboard: refuse before anything is recorded or reserved.
            throw ApiException.unprocessable("rail_switched_off",
                    "This payment method is temporarily switched off. Please try another method or try again later.");
        }
        if (!rails.get(rail).supports(direction, request.channel(), request.network()))
            throw ApiException.unprocessable("rail_operation_unavailable", "This network does not support the requested operation");
        if (amount <= 0) throw ApiException.badRequest("invalid_amount", "Amount must be positive");
        UUID id = UUID.randomUUID();
        String reference = References.next(switch (direction) {
            case "charge" -> "EPC";
            case "payout" -> "EPP";
            default -> "EPR";
        }).replace("-", "");
        db.sql("""
                INSERT INTO rail_transaction
                    (id, rail, direction, reference, purpose, purpose_id, amount, channel, msisdn, request)
                VALUES (:id, :rail, :direction, :reference, :purpose, :purposeId, :amount, :channel, :msisdn,
                        CAST(:request AS jsonb))""")
                .param("id", id).param("rail", rail).param("direction", direction)
                .param("reference", reference).param("purpose", purpose).param("purposeId", purposeId)
                .param("amount", amount).param("channel", request.channel()).param("msisdn", request.msisdn())
                .param("request", json.writeValueAsString(request)).update();
        return find(id).orElseThrow();
    }

    /**
     * Records an inbound partner callback once per (rail, dedupe key). Returns false for a duplicate, so the
     * caller processes each notification exactly once.
     */
    @Transactional
    public boolean recordCallbackOnce(String rail, String dedupeKey, String reference, String eventType, String payload) {
        return db.sql("""
                INSERT INTO rail_callback (id, rail, dedupe_key, reference, event_type, payload)
                VALUES (:id, :rail, :key, :ref, :type, CAST(:payload AS jsonb)) ON CONFLICT (rail, dedupe_key) DO NOTHING""")
                .param("id", UUID.randomUUID()).param("rail", rail).param("key", dedupeKey).param("ref", reference)
                .param("type", eventType).param("payload", payload).update() == 1;
    }

    /**
     * The request for refunding {@code original} over its own rail: same channel, account and network (bank
     * or wallet institution), so rails that refund by crediting the payer know where to send it.
     */
    public Request refundRequestFor(RailTx original, String description) {
        String network = null;
        try {
            if (original.request() != null) network = json.readValue(original.request(), Request.class).network();
        } catch (RuntimeException unreadable) {
            log.warn("Could not read original request of {}: {}", original.reference(), unreadable.getMessage());
        }
        return new Request(original.channel(), original.msisdn(), network, null, null, description, null, null,
                null, null, original.reference(), original.railReference());
    }

    public Optional<RailTx> find(UUID id) {
        return db.sql("SELECT * FROM rail_transaction WHERE id = :id").param("id", id)
                .query(RailTransactions::map).optional();
    }

    /** True when the rail reported this transaction succeeded after it had been recorded as failed. */
    public boolean paidAfterFailure(UUID id) {
        return db.sql("SELECT late_success_at IS NOT NULL FROM rail_transaction WHERE id = :id")
                .param("id", id).query(Boolean.class).optional().orElse(false);
    }

    /** True when any rail transaction for this purpose was reported succeeded after it had been recorded as failed. */
    public boolean anyPaidAfterFailure(String purpose, UUID purposeId) {
        return db.sql("""
                SELECT EXISTS (SELECT 1 FROM rail_transaction
                               WHERE purpose = :p AND purpose_id = :id AND late_success_at IS NOT NULL)""")
                .param("p", purpose).param("id", purposeId).query(Boolean.class).single();
    }

    public Optional<RailTx> findByReference(String reference) {
        return db.sql("SELECT * FROM rail_transaction WHERE reference = :r").param("r", reference)
                .query(RailTransactions::map).optional();
    }

    private static RailTx map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new RailTx(rs.getObject("id", UUID.class), rs.getString("rail"), rs.getString("direction"),
                rs.getString("reference"), rs.getString("purpose"), rs.getObject("purpose_id", UUID.class),
                rs.getLong("amount"), rs.getString("currency"), rs.getString("channel"), rs.getString("msisdn"),
                rs.getString("status"), rs.getString("rail_reference"), rs.getString("redirect_url"),
                rs.getString("failure_reason"), rs.getString("request"),
                rs.getObject("created_at", OffsetDateTime.class));
    }

    private record SendOutcome(Result result, boolean backstopDenied) {}

    private static LocalDate accraDate(RailTx t) {
        return t.createdAt() != null
                ? t.createdAt().atZoneSameInstant(ACCRA_ZONE).toLocalDate()
                : LocalDate.now(ACCRA_ZONE);
    }

    /**
     * Sends a {@code created} transaction to its rail exactly once. Must be
     * called outside any transaction so the intent is durable before the call.
     */
    public RailTx submit(UUID id) {
        // Claim: only one caller moves created -> unknown before the call. If we crash
        // mid-call the row stays 'unknown' and recovery queries by reference.
        Boolean claimed = tx.execute(s -> db.sql("""
                UPDATE rail_transaction SET status = 'unknown', updated_at = now(),
                       next_check_at = now() + interval '30 seconds'
                WHERE id = :id AND status = 'created'""").param("id", id).update() == 1);
        RailTx current = find(id).orElseThrow();
        if (!Boolean.TRUE.equals(claimed)) return current;
        SendOutcome outcome = send(current);
        String source = outcome.backstopDenied() ? "submit-backstop-denied" : "submit";
        apply(id, outcome.result(), source);
        return find(id).orElseThrow();
    }

    private SendOutcome send(RailTx t) {
        if (custodianBackstop != null && ("payout".equals(t.direction()) || "refund".equals(t.direction()))) {
            var decision = custodianBackstop.authorizeOutboundDisbursement(
                    t.id(), t.reference(), t.rail(), t.direction(), t.amount(), t.currency());
            if (!decision.allowed()) {
                return new SendOutcome(Result.unavailable(decision.reason()), true);
            }
        }
        PaymentRail rail = rails.get(t.rail());
        Request r = json.readValue(t.request(), Request.class);
        long startedAt = System.nanoTime();
        try {
            Result res = switch (t.direction()) {
                case "charge" -> TemporaryBankTransfers.isBankCharge(t.direction(), t.channel())
                        ? provisionTemporaryAccount(t, rail)
                        : rail.charge(new PaymentRail.Charge(t.reference(), t.amount(), t.currency(), r.channel(),
                                r.msisdn(), r.network(), r.email(), r.customerName(), r.description(), r.returnUrl()));
                case "payout" -> rail.payout(new PaymentRail.Payout(t.reference(), t.amount(), t.currency(),
                        r.type() == null ? "momo" : r.type(), r.network(), r.accountNumber() != null ? r.accountNumber() : r.msisdn(),
                        r.accountName(), r.description()));
                case "refund" -> rail.refund(new PaymentRail.Refund(t.reference(), r.originalReference(),
                        r.originalRailReference(), t.amount(), t.currency(), r.msisdn(), r.network()));
                default -> throw new IllegalStateException(t.direction());
            };
            recordHealth(rail, res.status() != Status.UNAVAILABLE && res.status() != Status.UNKNOWN,
                    res.status() == Status.UNKNOWN, startedAt);
            return new SendOutcome(res, false);
        } catch (RuntimeException e) {
            log.warn("Rail {} call for {} failed: {}", t.rail(), t.reference(),
                    TemporaryBankTransfers.isBankCharge(t.direction(), t.channel())
                            ? e.getClass().getSimpleName() : e.toString());
            recordHealth(rail, false, false, startedAt);
            return new SendOutcome(Result.unknown(e.getClass().getSimpleName()), false);
        }
    }

    private Result provisionTemporaryAccount(RailTx tx, PaymentRail rail) {
        OffsetDateTime deadline = temporaryBank.deadline(tx.id());
        if (!rails.permitsNewTemporaryBankAccounts(tx.rail()) || !switchedOn("charge", "bank", tx.rail())
                || !deadline.isAfter(OffsetDateTime.now())) {
            // Claiming created -> unknown is exclusive; this branch has not called the provider.
            return Result.bankClosedUnpaid(null);
        }
        if (!(rail instanceof TemporaryBankAccountRail bank)) {
            return Result.unknown("Temporary bank account is not configured");
        }
        return bank.provisionTemporaryAccount(new TemporaryBankAccountRail.AccountRequest(
                tx.reference(), tx.amount(), tx.currency(), deadline));
    }

    /** Feeds the backup decision for later payments. A declined customer is an answer, so it counts as healthy. */
    private void recordHealth(PaymentRail rail, boolean answered, boolean timeout, long startedAt) {
        if (health != null && !rail.reportsOwnHealth()) {
            health.record(rail.name(), answered, timeout, (System.nanoTime() - startedAt) / 1_000_000);
        }
    }

    /** Applies a rail result under a row lock. Safe to call repeatedly and out of order. */
    public void apply(UUID id, Result result, String source) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            tx.executeWithoutResult(s -> applyLocked(id, result, source));
        } else {
            txRetry.execute(() -> {
                applyLocked(id, result, source);
                return null;
            });
        }
    }

    /**
     * Applies a rail result and says what happened: {@code applied:STATUS} when the record moved or was confirmed,
     * {@code ignored:recorded} when a final record was left as it was, and {@code held:mismatch} when a record
     * held for an amount mismatch got a further report, which only an operator recheck can settle.
     */
    private String applyLocked(UUID id, Result result, String source) {
        RailTx t = db.sql("SELECT * FROM rail_transaction WHERE id = :id FOR UPDATE")
                .param("id", id).query(RailTransactions::map).single();
        if (TemporaryBankTransfers.isBankCharge(t.direction(), t.channel())) {
            if (!temporaryBank.knownAttempt(id)) {
                ops.raise("temporary_bank_account_review", "high", "rail_tx:" + t.reference(),
                        Map.of("reason", "bank_account_binding_missing", "rail", t.rail()));
                return "held:missing_bank_binding";
            }
            result = temporaryBank.verify(t, result, source);
        }
        boolean terminal = Set.of("succeeded", "failed", "mismatch", "returned").contains(t.status());
        Status status = result.status();
        if (status == Status.RETURNED) {
            if (t.status().equals("succeeded") && !t.direction().equals("charge")) {
                db.sql("""
                        UPDATE rail_transaction SET status = 'returned', updated_at = now(), failure_reason = :reason
                        WHERE id = :id""").param("id", id).param("reason", result.message()).update();
                if (custodianBackstop != null) {
                    custodianBackstop.onOutboundReturned(t.id(), t.amount(), t.currency(), accraDate(t));
                }
                events.publishEvent(new RailEvents.Returned(id, t.rail(), t.direction(), t.purpose(), t.purposeId(),
                        t.amount(), result.message()));
            } else if (!t.status().equals("returned")) {
                ops.raise("rail_unexpected_return", "high", "rail_tx:" + t.reference(), Map.of(
                        "recorded", t.status(), "source", source, "rail", t.rail(), "amount", t.amount()));
                return "ignored:" + t.status();
            }
            return "applied:" + status;
        }
        if (terminal && t.status().equals("mismatch")) {
            // The rail already reported a different amount. A later report, even one with the right amount, is
            // not trusted on its own word: an operator rechecks the rail, which settles the record either way.
            if (status != Status.PENDING && status != Status.UNKNOWN) {
                ops.raise("rail_mismatch_followup", "high", "rail_tx:" + t.reference(), Map.of(
                        "recorded", t.failureReason() == null ? "mismatch" : t.failureReason(),
                        "reported", status.name(), "reportedAmount", String.valueOf(result.amount()),
                        "expected", t.amount(), "source", source, "rail", t.rail(),
                        "action", "Recheck this transaction with the rail from the operations console."));
            }
            return "held:mismatch";
        }
        if (terminal) {
            boolean same = (status == Status.SUCCEEDED && t.status().equals("succeeded"))
                    || (status == Status.FAILED && t.status().equals("failed"));
            boolean contradictory = (status == Status.SUCCEEDED && t.status().equals("failed"))
                    || (status == Status.FAILED && t.status().equals("succeeded"));
            if (contradictory) {
                boolean lateSuccess = status == Status.SUCCEEDED;
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("recorded", t.status());
                details.put("reported", status.name());
                details.put("source", source);
                details.put("rail", t.rail());
                details.put("direction", t.direction());
                details.put("amount", t.amount());
                if (lateSuccess) {
                    details.put("reportedAmount", String.valueOf(result.amount()));
                    details.put("note", lateSuccessNote(t));
                }
                ops.raise("rail_status_conflict", "high", "rail_tx:" + t.reference(), details);
                if (lateSuccess) recordLateSuccess(t, result);
                return "ignored:" + t.status();
            } else if (!same) {
                log.debug("Ignoring {} for terminal {} {}", status, t.status(), t.reference());
                return "ignored:" + t.status();
            }
            return "applied:" + status;
        }
        switch (status) {
            case SUCCEEDED -> {
                if (result.amount() == null || result.amount() != t.amount()
                        || result.currency() == null || !result.currency().equalsIgnoreCase(t.currency())
                        || result.railReference() == null || result.railReference().isBlank()
                        || (result.fee() != null && result.fee() < 0)) {
                    String mismatchReason = "Rail reported " + result.amount() + " " + result.currency();
                    db.sql("""
                            UPDATE rail_transaction SET status = 'mismatch', updated_at = now(), completed_at = now(),
                                   rail_reference = coalesce(:pref, rail_reference),
                                   failure_reason = :reason WHERE id = :id""")
                            .param("id", id).param("pref", result.railReference())
                            .param("reason", mismatchReason).update();
                    ops.raise("rail_amount_mismatch", "high", "rail_tx:" + t.reference(), Map.of(
                            "expected", t.amount(), "reported", String.valueOf(result.amount()),
                            "currency", String.valueOf(result.currency()), "rail", t.rail(),
                            "direction", t.direction()));
                    events.publishEvent(new RailEvents.Mismatch(id, t.rail(), t.direction(), t.purpose(),
                            t.purposeId(), t.amount(), result.amount(), result.currency(), mismatchReason));
                    return "held:mismatch";
                }
                long fee = result.fee() == null ? 0 : result.fee();
                db.sql("""
                        UPDATE rail_transaction SET status = 'succeeded', updated_at = now(), completed_at = now(),
                               rail_reference = coalesce(:pref, rail_reference), rail_fee = :fee
                        WHERE id = :id""")
                        .param("id", id).param("pref", result.railReference()).param("fee", fee).update();
                postRailFee(t, fee);
                if (custodianBackstop != null && ("payout".equals(t.direction()) || "refund".equals(t.direction()))) {
                    custodianBackstop.onOutboundSucceeded(t.id(), t.amount(), t.currency(), accraDate(t));
                }
                events.publishEvent(new RailEvents.Succeeded(id, t.rail(), t.direction(), t.purpose(),
                        t.purposeId(), t.amount(), fee));
            }
            case FAILED -> {
                db.sql("""
                        UPDATE rail_transaction SET status = 'failed', updated_at = now(), completed_at = now(),
                               rail_reference = coalesce(:pref, rail_reference), failure_reason = :reason
                        WHERE id = :id""")
                        .param("id", id).param("pref", result.railReference())
                        .param("reason", result.message()).update();
                if (custodianBackstop != null && ("payout".equals(t.direction()) || "refund".equals(t.direction()))) {
                    custodianBackstop.onOutboundReleased(t.id(), t.amount(), t.currency(), accraDate(t));
                }
                events.publishEvent(new RailEvents.Failed(id, t.rail(), t.direction(), t.purpose(),
                        t.purposeId(), t.amount(), result.message()));
            }
            case PENDING -> db.sql("""
                    UPDATE rail_transaction SET status = 'pending', updated_at = now(),
                           rail_reference = coalesce(:pref, rail_reference),
                           redirect_url = coalesce(:url, redirect_url),
                           next_check_at = now() + make_interval(secs => least(600, 15 * power(2, least(check_attempts, 10))))
                    WHERE id = :id""")
                    .param("id", id).param("pref", result.railReference()).param("url", result.redirectUrl()).update();
            case UNKNOWN -> {
                db.sql("""
                        UPDATE rail_transaction SET status = 'unknown', updated_at = now(),
                               next_check_at = now() + make_interval(secs => least(1800, 30 * power(2, least(check_attempts, 10))))
                        WHERE id = :id""").param("id", id).update();
                if (!"submit".equals(source) && checkAttempts(id) >= maxUnknownChecks) {
                    ops.raise("rail_result_unknown", "high", "rail_tx:" + t.reference(), Map.of(
                            "rail", t.rail(), "direction", t.direction(), "amount", t.amount()));
                }
            }
            case NOT_FOUND -> handleNotFound(t);
            case UNAVAILABLE -> {
                boolean preSubmission = t.status().equals("created")
                        || "submit".equals(source)
                        || "submit-backstop-denied".equals(source);
                if (preSubmission) {
                    db.sql("""
                            UPDATE rail_transaction SET status = 'failed', updated_at = now(), completed_at = now(),
                                    failure_reason = :reason WHERE id = :id""")
                            .param("id", id).param("reason", result.message()).update();
                    if (custodianBackstop != null && ("payout".equals(t.direction()) || "refund".equals(t.direction()))
                            && !"submit-backstop-denied".equals(source)) {
                        custodianBackstop.onOutboundReleased(t.id(), t.amount(), t.currency(), accraDate(t));
                    }
                    events.publishEvent(new RailEvents.Failed(id, t.rail(), t.direction(), t.purpose(),
                            t.purposeId(), t.amount(), result.message()));
                } else {
                    // Post-submission UNAVAILABLE: keep unknown/pending for retry and NEVER release funds.
                    db.sql("""
                            UPDATE rail_transaction SET updated_at = now(),
                                   next_check_at = now() + make_interval(secs => least(1800, 30 * power(2, least(check_attempts, 10))))
                            WHERE id = :id""").param("id", id).update();
                    if (!"submit".equals(source) && checkAttempts(id) >= maxUnknownChecks) {
                        ops.raise("rail_result_unknown", "high", "rail_tx:" + t.reference(), Map.of(
                                "rail", t.rail(), "direction", t.direction(), "amount", t.amount()));
                    }
                }
            }
        }
        return "applied:" + status;
    }

    /** What an operator's recheck of a mismatched charge found, and the record's status afterwards. */
    public record RecheckOutcome(String reference, String railReported, String status) {}

    /**
     * Asks the rail again about a charge held for an amount mismatch. Only the rail's own answer settles it:
     * the exact amount and currency succeed it (the checkout or top-up completes as normal), a failure fails it
     * (the checkout reopens), and anything else, including the wrong amount again, leaves it held.
     */
    public RecheckOutcome recheckMismatch(String reference) {
        RailTx t = findByReference(reference)
                .orElseThrow(() -> ApiException.notFound("Rail transaction not found"));
        if (!"charge".equals(t.direction())) {
            throw ApiException.conflict("not_a_charge", "Only customer charges are rechecked here");
        }
        if (!"mismatch".equals(t.status())) {
            throw ApiException.conflict("not_mismatched", "This transaction is " + t.status() + ", not held for a mismatch");
        }
        if (!rails.names().contains(t.rail())) {
            throw ApiException.conflict("rail_not_configured", "Rail " + t.rail() + " is not configured here");
        }
        Result result = safeQuery(rails.get(t.rail()), t); // outside the transaction: no lock held across HTTP
        String status = txRetry.execute(() -> {
            String current = db.sql("SELECT status FROM rail_transaction WHERE id = :id FOR UPDATE")
                    .param("id", t.id()).query(String.class).single();
            if (!"mismatch".equals(current)) return current;
            if (result.status() != Status.SUCCEEDED && result.status() != Status.FAILED) return current;
            // Reopen the record so the normal path checks the amount again and tells the owning module.
            db.sql("UPDATE rail_transaction SET status = 'pending', completed_at = NULL, updated_at = now() WHERE id = :id")
                    .param("id", t.id()).update();
            applyLocked(t.id(), result, "operator-recheck");
            return db.sql("SELECT status FROM rail_transaction WHERE id = :id")
                    .param("id", t.id()).query(String.class).single();
        });
        return new RecheckOutcome(t.reference(), result.status().name(), status);
    }

    /** What the late success means for this kind of transaction, for the rail_status_conflict ops item. */
    private static String lateSuccessNote(RailTx t) {
        String lead = "The rail reports this " + t.direction() + " succeeded after ELEPAY recorded it as failed: the"
                + " money moved. ";
        if ("charge".equals(t.direction())) {
            return lead + "It is kept in system suspense, out of every merchant and wallet balance; refund the payer"
                    + " (see the late_charge_refund_due item).";
        }
        return lead + switch (t.purpose()) {
            case "payout" -> "The funds released by the failure were taken back from the owner's available balance"
                    + " into a hold, and the owner's payouts stopped until operations resolve it"
                    + " (see the payout_late_success_held item).";
            case "refund" -> "The refund is completed if it was not retried; if it was, the second payment is"
                    + " recorded against " + Ledger.LATE_RAIL_SUCCESS_RECEIVABLE + " (see refund_paid_twice).";
            case "wallet_topup_refund" -> "The top-up return is completed from refunds_in_flight; do not retry it or"
                    + " credit the customer's wallet.";
            case "revenue_sweep" -> "The sweep is recorded as paid out of earned revenue; do not sweep it again.";
            default -> "No automatic correction exists for purpose " + t.purpose() + "; review it by hand.";
        };
    }

    private static String currencyOf(RailTx t) {
        return t.currency() == null || t.currency().isBlank() ? Ledger.GHS : t.currency().toUpperCase(Locale.ROOT);
    }

    private String clearingOf(RailTx t) {
        return ledger.clearingStripe(t.rail(), currencyOf(t), t.purposeId() != null ? t.purposeId() : t.id());
    }

    /** The rail's fee for a transaction it completed, keyed on the reference so it is posted at most once. */
    private void postRailFee(RailTx t, long fee) {
        if (fee <= 0) return;
        String cur = currencyOf(t);
        String feeAcct = "system:rail_fees:" + cur;
        ledger.openSystem(feeAcct, "rail_fees", cur, true);
        ledger.post(Ledger.Posting.of("rail-fee", t.reference(), "rail_fee", List.of(
                Ledger.Leg.debit(feeAcct, fee),
                Ledger.Leg.credit(clearingOf(t), fee))));
    }

    /**
     * A rail reported SUCCEEDED for a transaction already recorded as {@code failed}: the money moved after all.
     * Runs once per rail transaction ({@code late_success_at}); a replayed callback or query changes nothing more.
     *
     * <ul>
     * <li>Charge: the payer's money is in clearing but no merchant was credited (the checkout or top-up failed,
     *     expired or was paid another way). It is moved to suspense, out of every merchant balance, and an
     *     operations item asks for it to be refunded to the payer.</li>
     * <li>Payout or refund: the failure released the funds (to the owner's available balance, or kept them for a
     *     retry). The owning module takes them back on {@link RailEvents.LateSucceeded}, in this transaction.</li>
     * </ul>
     * The rail transaction stays {@code failed}: listeners and reports treat it as terminal.
     */
    private void recordLateSuccess(RailTx t, Result result) {
        int first = db.sql("""
                UPDATE rail_transaction SET late_success_at = now(), late_success_amount = :amt,
                       late_success_rail_reference = :pref, updated_at = now()
                WHERE id = :id AND late_success_at IS NULL""")
                .param("id", t.id()).param("amt", result.amount()).param("pref", result.railReference()).update();
        if (first == 0) {
            log.info("Late success for {} was already recorded; ignoring replay", t.reference());
            return;
        }
        boolean exact = result.amount() != null && result.amount() == t.amount()
                && result.currency() != null && result.currency().equalsIgnoreCase(currencyOf(t));
        if (exact && result.fee() != null && result.fee() > 0) {
            postRailFee(t, result.fee());
        }
        if (t.direction().equals("charge")) {
            if (!exact) {
                ops.raise("late_charge_success_unapplied", "high", "rail_tx:" + t.reference(), Map.of(
                        "railTx", t.id().toString(), "purpose", t.purpose(), "purposeId", String.valueOf(t.purposeId()),
                        "expected", t.amount(), "reported", String.valueOf(result.amount()),
                        "currency", String.valueOf(result.currency()),
                        "note", "The rail reports collecting a different amount after the payment failed; nothing"
                                + " was posted. Reconcile with the rail statement and refund the payer."));
                return;
            }
            String cur = currencyOf(t);
            String suspense = "system:suspense:" + cur;
            ledger.openSystem(suspense, "suspense", cur, true);
            var posted = ledger.post(Ledger.Posting.of("late-charge-success", t.id().toString(), "suspense", List.of(
                            Ledger.Leg.debit(clearingOf(t), t.amount()),
                            Ledger.Leg.credit(suspense, t.amount())))
                    .describedAs("Late success of failed charge " + t.reference() + ": refund due to payer")
                    .withMetadata(Map.of("railTx", t.id().toString(), "purpose", t.purpose(),
                            "purposeId", String.valueOf(t.purposeId()))));
            ops.raise("late_charge_refund_due", "high", "rail_tx:" + t.reference(), Map.of(
                    "railTx", t.id().toString(), "purpose", t.purpose(), "purposeId", String.valueOf(t.purposeId()),
                    "amount", t.amount(), "currency", cur, "rail", t.rail(),
                    "journalTx", posted.transactionId().toString(),
                    "note", "Collected after the payment was recorded as failed. Held in " + suspense
                            + ", not in any merchant balance. Refund the payer of this rail transaction."));
        } else if (custodianBackstop != null) {
            // The money did leave the trust account: count it as settled outflow (released on failure).
            custodianBackstop.onOutboundSucceeded(t.id(), t.amount(), t.currency(), accraDate(t));
        }
        events.publishEvent(new RailEvents.LateSucceeded(t.id(), t.rail(), t.direction(), t.purpose(), t.purposeId(),
                t.amount(), result.amount(), result.railReference()));
    }

    private void handleNotFound(RailTx t) {
        boolean graceElapsed = t.createdAt().isBefore(OffsetDateTime.now().minusMinutes(10));
        if (t.direction().equals("charge")) {
            if (graceElapsed) {
                // The rail never registered this reference, so the customer cannot have paid it.
                db.sql("""
                        UPDATE rail_transaction SET status = 'failed', updated_at = now(), completed_at = now(),
                               failure_reason = 'Not found at rail' WHERE id = :id""").param("id", t.id()).update();
                events.publishEvent(new RailEvents.Failed(t.id(), t.rail(), t.direction(), t.purpose(),
                        t.purposeId(), t.amount(), "Not found at rail"));
            } else {
                // Grace period not yet elapsed: back off next_check_at so scheduled recovery does not
                // tight-loop every 15s hammering the partner rail until the 10-minute grace window expires.
                db.sql("""
                        UPDATE rail_transaction SET updated_at = now(),
                               next_check_at = now() + make_interval(secs => least(600, 30 * power(2, least(check_attempts, 10))))
                        WHERE id = :id""").param("id", t.id()).update();
            }
            return;
        }
        // Payouts and refunds that never reached the rail are re-sent with the SAME
        // reference, which rails treat as idempotent. Release custodian reservation
        // before resetting to 'created' so retry does not double-reserve daily outflow.
        if (custodianBackstop != null && ("payout".equals(t.direction()) || "refund".equals(t.direction()))) {
            custodianBackstop.onOutboundReleased(t.id(), t.amount(), t.currency(), accraDate(t));
        }
        db.sql("UPDATE rail_transaction SET status = 'created', updated_at = now() WHERE id = :id")
                .param("id", t.id()).update();
        // A rail that keeps refusing the same request (e.g. a WAF block or a permanent validation error
        // returned as HTTP 5xx) would otherwise be resent forever without anyone being told.
        if (checkAttempts(t.id()) >= maxUnknownChecks) {
            ops.raise("rail_resubmission_loop", "high", "rail_tx:" + t.reference(), Map.of(
                    "rail", t.rail(), "direction", t.direction(), "amount", t.amount(),
                    "attempts", checkAttempts(t.id())));
        }
    }

    private int checkAttempts(UUID id) {
        return db.sql("SELECT check_attempts FROM rail_transaction WHERE id = :id").param("id", id)
                .query(Integer.class).single();
    }

    // ---- callbacks ---------------------------------------------------------------------

    public record CallbackOutcome(boolean duplicate, String outcome) {}

    private Optional<RailTx> findMatchingCallbackTx(String railName, PaymentRail.Callback callback) {
        if (rails.get(railName) instanceof TemporaryBankAccountRail) {
            if (callback.reference() == null || !"charge".equals(callback.direction())) return Optional.empty();
            return findByReference(callback.reference()).filter(t -> t.rail().equals(railName)
                    && TemporaryBankTransfers.isBankCharge(t.direction(), t.channel()));
        }
        Optional<RailTx> match = Optional.empty();
        if (callback.reference() != null) {
            UUID asUuid = null;
            try {
                asUuid = UUID.fromString(callback.reference());
            } catch (IllegalArgumentException ignored) {}
            if (asUuid != null) {
                match = db.sql("""
                        SELECT * FROM rail_transaction
                        WHERE reference = :r OR purpose_id = :uuid
                        ORDER BY created_at DESC LIMIT 1""")
                        .param("r", callback.reference()).param("uuid", asUuid)
                        .query(RailTransactions::map).optional();
            } else {
                match = findByReference(callback.reference());
            }
        }
        if (match.isEmpty() && callback.railReference() != null) {
            match = db.sql("""
                    SELECT * FROM rail_transaction
                    WHERE rail = :p AND rail_reference = :r
                    ORDER BY created_at DESC LIMIT 1""")
                    .param("p", railName).param("r", callback.railReference())
                    .query(RailTransactions::map).optional();
        }
        return match;
    }

    /** Verifies, deduplicates and applies a rail callback. */
    public CallbackOutcome handleCallback(String railName, Map<String, String> headers, String body) {
        PaymentRail rail = rails.get(railName);
        boolean bankCallback = rail instanceof TemporaryBankAccountRail;
        PaymentRail.Callback callback;
        try {
            callback = rail.verifyCallback(headers, body);
        } catch (PaymentRail.InvalidCallbackException e) {
            throw new ApiException(org.springframework.http.HttpStatus.UNAUTHORIZED, "invalid_callback",
                    bankCallback ? "Bank callback could not be verified" : e.getMessage());
        }
        if (bankCallback && (callback.dedupeKey() == null || !callback.dedupeKey().matches("[A-Za-z0-9._:-]{1,128}")
                || callback.reference() == null || !callback.reference().matches("[A-Za-z0-9-]{1,64}"))) {
            throw ApiException.badRequest("invalid_bank_callback", "Bank callback lacks a verified event and checkout reference");
        }
        UUID callbackId = UUID.randomUUID();
        // Do not store payer identities, account numbers or raw partner webhook bodies on bank transfers.
        String payloadJson = bankCallback ? "{}" : json.writeValueAsString(json.readTree(body));
        String eventType = bankCallback ? "temporary_bank_account" : callback.eventType();

        // Perform external HTTP status verification outside the database transaction when the callback
        // is non-authoritative or carries no direct result, avoiding holding DB locks/connections across HTTP I/O.
        Result preQueriedResult = callback.result();
        if (!rail.callbacksAreAuthoritative() || preQueriedResult == null) {
            boolean alreadySeen = db.sql("""
                    SELECT EXISTS (
                        SELECT 1 FROM rail_callback WHERE rail = :rail AND dedupe_key = :key
                    )""")
                    .param("rail", railName).param("key", callback.dedupeKey())
                    .query(Boolean.class).single();
            if (alreadySeen) {
                return new CallbackOutcome(true, "duplicate");
            }
            Optional<RailTx> preMatch = findMatchingCallbackTx(railName, callback);
            if (preMatch.isPresent() && preMatch.get().rail().equals(railName)) {
                preQueriedResult = safeQuery(rail, preMatch.get());
            }
        }
        final Result effectiveCallbackResult = preQueriedResult;

        return txRetry.execute(() -> {
            boolean fresh = db.sql("""
                    INSERT INTO rail_callback (id, rail, dedupe_key, reference, event_type, payload)
                    VALUES (:id, :rail, :key, :reference, :type, CAST(:payload AS jsonb))
                    ON CONFLICT (rail, dedupe_key) DO NOTHING""")
                    .param("id", callbackId).param("rail", railName).param("key", callback.dedupeKey())
                    .param("reference", callback.reference()).param("type", eventType)
                    .param("payload", payloadJson).update() == 1;
            if (!fresh) return new CallbackOutcome(true, "duplicate");

            Optional<RailTx> match = findMatchingCallbackTx(railName, callback);
            String outcome;
            if (match.isEmpty() || !match.get().rail().equals(railName)) {
                ops.raise("callback_unknown_reference", "medium", "callback:" + railName + ":" + callback.dedupeKey(),
                        Map.of("reference", String.valueOf(callback.reference()), "event", String.valueOf(eventType)));
                outcome = "unmatched";
            } else {
                RailTx t = match.get();
                Result result = effectiveCallbackResult != null ? effectiveCallbackResult
                        : bankCallback ? Result.unknown("Waiting for bank confirmation") : safeQuery(rail, t);
                outcome = applyLocked(t.id(), result, "callback");
            }
            db.sql("UPDATE rail_callback SET outcome = :o WHERE id = :id")
                    .param("o", outcome).param("id", callbackId).update();
            return new CallbackOutcome(false, outcome);
        });
    }

    private Result safeQuery(PaymentRail rail, RailTx t) {
        try {
            return rail.query(t.direction(), t.reference(), t.railReference());
        } catch (RuntimeException e) {
            return Result.unknown(e.getClass().getSimpleName());
        }
    }

    // ---- recovery ----------------------------------------------------------------------

    @Scheduled(fixedDelayString = "${elepay.rails.recovery-ms:15000}")
    void scheduledRecovery() {
        if (!recoveryEnabled) return;
        if (jobLock != null) {
            jobLock.runIfLeader("rail-recovery", () -> recover(50, false));
        } else {
            recover(50, false);
        }
    }

    /**
     * Resolves delayed or missing confirmations by querying rails. With
     * {@code force}, ignores the backoff schedule (operator action and tests).
     */
    /** Moves a held record to the back of the recovery queue so it cannot be picked first on every run. */
    private void deferRecovery(UUID id) {
        tx.executeWithoutResult(s -> db.sql("""
                UPDATE rail_transaction SET next_check_at = now() + interval '5 minutes', updated_at = now()
                WHERE id = :id AND status = 'created'""").param("id", id).update());
    }

    public int recover(int limit, boolean force) {
        List<UUID> due = db.sql("""
                SELECT id FROM rail_transaction
                WHERE status IN ('created', 'pending', 'unknown') AND (:force OR next_check_at <= now())
                -- Confirmations first: unsent payouts (which a kill switch may be holding) can never crowd
                -- out the polling that confirms customers' payments.
                ORDER BY (status = 'created' AND direction <> 'charge'), next_check_at
                LIMIT :limit""")
                .param("force", force).param("limit", limit).query(UUID.class).list();
        int resolved = 0;
        for (UUID id : due) {
            RailTx t = find(id).orElseThrow();
            if (!rails.names().contains(t.rail())) {
                ops.raise("rail_not_configured", "high", "rail_tx:" + t.reference(), Map.of("rail", t.rail()));
                tx.executeWithoutResult(s -> db.sql("""
                        UPDATE rail_transaction SET next_check_at = now() + interval '1 hour', updated_at = now()
                        WHERE id = :id""").param("id", id).update());
                continue; // Historic records remain intact; never reroute without authoritative evidence.
            }
            try {
                if (t.status().equals("created")) {
                    // Either never submitted (crash before call) or reset after NOT_FOUND.
                    boolean stale = t.createdAt().isBefore(OffsetDateTime.now().minusSeconds(30));
                    if (force || stale) {
                        if (t.direction().equals("charge")) {
                            // A charge that was never sent is abandoned rather than sent late.
                            apply(id, safeQuery(rails.get(t.rail()), t), "recovery");
                        } else {
                            if (!switchedOn(t.direction(), t.channel(), t.rail())) {
                                log.warn("Skipping recovery resubmission of {} {}: rail switched off",
                                        t.direction(), t.reference());
                                deferRecovery(id); // stays 'created'; resent once the switch is back on
                                continue;
                            }
                            if ("payout".equals(t.direction()) && killSwitch != null) {
                                try {
                                    UUID merchantId = ("payout".equals(t.purpose()) && t.purposeId() != null && payouts != null)
                                            ? payouts.findMerchantOwner(t.purposeId()).orElse(null)
                                            : null;
                                    killSwitch.requirePayoutsAllowed(merchantId);
                                } catch (ApiException blocked) {
                                    log.warn("Skipping recovery resubmission of payout {} due to kill switch: {}",
                                            t.reference(), blocked.getMessage());
                                    deferRecovery(id);
                                    continue;
                                }
                            }
                            submit(id);
                        }
                        String after = find(id).orElseThrow().status();
                        if (!after.equals(t.status()) && Set.of("succeeded", "failed", "mismatch").contains(after)) {
                            resolved++;
                        }
                    }
                    continue;
                }
                tx.executeWithoutResult(s -> db.sql("UPDATE rail_transaction SET check_attempts = check_attempts + 1 WHERE id = :id")
                        .param("id", id).update());
                Result result = safeQuery(rails.get(t.rail()), t);
                apply(id, result, "recovery");
                String after = find(id).orElseThrow().status();
                if (!after.equals(t.status()) && Set.of("succeeded", "failed", "mismatch").contains(after)) resolved++;
            } catch (RuntimeException e) {
                log.error("Recovery failed for rail_tx {} ({}): {}", t.reference(), id, e.getMessage(), e);
                tx.executeWithoutResult(s -> db.sql("""
                        UPDATE rail_transaction SET next_check_at = now() + interval '5 minutes', updated_at = now()
                        WHERE id = :id""").param("id", id).update());
            }
        }
        return resolved;
    }

    public List<RailTx> open() {
        // Charges held for an amount mismatch are stuck until an operator rechecks them, so they are listed too.
        return db.sql("""
                SELECT * FROM rail_transaction
                WHERE status IN ('created','pending','unknown') OR (status = 'mismatch' AND direction = 'charge')
                ORDER BY created_at""")
                .query(RailTransactions::map).list();
    }
}
