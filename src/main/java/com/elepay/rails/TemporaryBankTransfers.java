package com.elepay.rails;

import com.elepay.common.OpsQueue;
import com.elepay.ledger.Ledger;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Persistence and evidence policy for one-order bank receiving accounts. Called under the rail row lock. */
final class TemporaryBankTransfers {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final Pattern NUMBER = Pattern.compile("[0-9]{6,34}");
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");

    private final JdbcClient db;
    private final OpsQueue ops;
    private final Ledger ledger;

    TemporaryBankTransfers(JdbcClient db, OpsQueue ops, Ledger ledger) {
        this.db = db;
        this.ops = ops;
        this.ledger = ledger;
    }

    static boolean isBankCharge(String direction, String channel) {
        return "charge".equals(direction) && "bank".equals(channel);
    }

    private record Attempt(OffsetDateTime requestedExpiry, String id, String bankName, String accountName,
                           String accountNumber, OffsetDateTime expiresAt) {}

    void create(RailTransactions.RailTx tx, OffsetDateTime expiry) {
        db.sql("""
                INSERT INTO temporary_bank_account_attempt (rail_tx_id, rail, requested_expires_at)
                VALUES (:tx, :rail, :expires)""")
                .param("tx", tx.id()).param("rail", tx.rail()).param("expires", expiry).update();
    }

    private Optional<Attempt> load(UUID id) {
        return db.sql("""
                SELECT requested_expires_at, assignment_id, bank_name, account_name, account_number, expires_at
                FROM temporary_bank_account_attempt WHERE rail_tx_id = :id""")
                .param("id", id).query((rs, row) -> new Attempt(
                        rs.getObject(1, OffsetDateTime.class), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getObject(6, OffsetDateTime.class))).optional();
    }

    OffsetDateTime deadline(UUID id) {
        return load(id).orElseThrow().requestedExpiry();
    }

    Optional<RailTransactions.BankInstructions> instructions(UUID id) {
        // Read eligibility and the account details in one database snapshot.
        return db.sql("""
                SELECT a.bank_name, a.account_name, a.account_number, a.expires_at, a.bank_qr_payload
                FROM temporary_bank_account_attempt a
                JOIN rail_transaction t ON t.id = a.rail_tx_id
                WHERE a.rail_tx_id = :tx AND a.expires_at > clock_timestamp()
                    AND t.status IN ('pending', 'unknown')
                    AND NOT EXISTS (
                        SELECT 1 FROM temporary_bank_account_credit c
                        WHERE c.rail_tx_id = a.rail_tx_id AND c.disposition <> 'checkout')
                """).param("tx", id).query((rs, row) -> new RailTransactions.BankInstructions(
                        rs.getString(1), rs.getString(2), rs.getString(3), rs.getObject(4, OffsetDateTime.class),
                        rs.getString(5))).optional();
    }

    boolean knownAttempt(UUID id) { return load(id).isPresent(); }

    boolean needsReview(UUID id) {
        return db.sql("""
                SELECT EXISTS(SELECT 1 FROM temporary_bank_account_credit
                    WHERE rail_tx_id = :tx AND disposition <> 'checkout')""")
                .param("tx", id).query(Boolean.class).single();
    }

    boolean windowEnded(UUID id) {
        return load(id).map(a -> a.expiresAt() == null ? a.requestedExpiry() : a.expiresAt())
                .filter(expiry -> !expiry.isAfter(OffsetDateTime.now())).isPresent();
    }

    private static boolean validId(String value) {
        return value != null && ID.matcher(value).matches();
    }

    private static boolean validLabel(String value, int max) {
        return value != null && !value.isBlank() && value.length() <= max
                && value.codePoints().noneMatch(c -> Character.isISOControl(c)
                        || Character.getType(c) == Character.FORMAT);
    }

    private void raise(String reason, RailTransactions.RailTx tx) {
        ops.raise("temporary_bank_account_review", "high", "rail_tx:" + tx.reference(),
                Map.of("reason", reason, "rail", tx.rail(), "expectedAmount", tx.amount(), "currency", tx.currency()));
    }

    private boolean persistAssignment(RailTransactions.RailTx tx, Attempt current,
                                      TemporaryBankAccountRail.Assignment assignment) {
        if (!validId(assignment.id()) || !validLabel(assignment.bankName(), 100)
                || !validLabel(assignment.accountName(), 120)
                || assignment.accountNumber() == null || !NUMBER.matcher(assignment.accountNumber()).matches()
                || assignment.expiresAt() == null
                || !assignment.expiresAt().isAfter(tx.createdAt())
                || assignment.expiresAt().isAfter(current.requestedExpiry())) return false;
        if (current.id() != null) {
            return current.id().equals(assignment.id()) && current.bankName().equals(assignment.bankName())
                    && current.accountName().equals(assignment.accountName())
                    && current.accountNumber().equals(assignment.accountNumber())
                    && current.expiresAt().isEqual(assignment.expiresAt());
        }
        // Refuse both recycled assignments and account numbers. Someone can copy the old bank details
        // after expiry, so issuing the same number again could otherwise attribute a late transfer to a new order.
        for (String lock : java.util.List.of("assignment:" + assignment.id(), "number:" + assignment.accountNumber())) {
            db.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
                    .param("key", "temporary-bank-account:" + tx.rail() + ":" + lock)
                    .query((rs, row) -> Boolean.TRUE).single();
        }
        String qr = TemporaryBankQr.validate(assignment, tx.amount(), tx.currency());
        if (qr != null) {
            // An issuer accidentally repeating an earlier code must not break manual transfer
            // instructions. Serialize uniqueness checks without exposing the payload as a lock key.
            db.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
                    .param("key", "temporary-bank-qr:" + TemporaryBankQr.fingerprint(qr))
                    .query((rs, row) -> Boolean.TRUE).single();
            if (db.sql("SELECT EXISTS(SELECT 1 FROM temporary_bank_account_attempt WHERE bank_qr_payload = :qr)")
                    .param("qr", qr).query(Boolean.class).single()) qr = null;
        }
        return db.sql("""
                UPDATE temporary_bank_account_attempt
                SET assignment_id = :assignment, bank_name = :bank, account_name = :name,
                    account_number = :number, expires_at = :expires, bank_qr_payload = :qr
                WHERE rail_tx_id = :tx AND assignment_id IS NULL AND NOT EXISTS (
                    SELECT 1 FROM temporary_bank_account_attempt
                    WHERE rail = :rail AND (assignment_id = :assignment OR account_number = :number))
                """)
                .param("assignment", assignment.id()).param("bank", assignment.bankName())
                .param("name", assignment.accountName()).param("number", assignment.accountNumber())
                .param("expires", assignment.expiresAt()).param("qr", qr).param("tx", tx.id()).param("rail", tx.rail()).update() == 1;
    }

    /**
     * Returns the result allowed through the common rail state machine. Unresolved evidence never
     * unlocks a checkout and can be seen by operations for reconciliation.
     */
    PaymentRail.Result verify(RailTransactions.RailTx tx, PaymentRail.Result result, String source) {
        Attempt current = load(tx.id()).orElseThrow();
        boolean terminal = switch (tx.status()) {
            case "succeeded", "failed", "mismatch", "returned" -> true;
            default -> false;
        };
        var assignment = result.bankAssignment();
        if (assignment != null && !terminal) {
            if (!persistAssignment(tx, current, assignment)) {
                raise("invalid_or_duplicate_account_assignment", tx);
                return PaymentRail.Result.unknown("Bank account assignment awaits reconciliation");
            }
            current = load(tx.id()).orElseThrow();
        }
        return switch (result.status()) {
            case SUCCEEDED -> verifyCredit(tx, current, result, source, terminal);
            case FAILED -> {
                var close = result.bankNoCredit();
                boolean same = close != null && java.util.Objects.equals(close.assignmentId(), current.id());
                boolean noReceipt = !db.sql("""
                        SELECT EXISTS(SELECT 1 FROM temporary_bank_account_credit WHERE rail_tx_id = :tx)""")
                        .param("tx", tx.id()).query(Boolean.class).single();
                if (same && noReceipt) {
                    yield new PaymentRail.Result(PaymentRail.Status.FAILED, current.id(), null, null,
                            null, null, "Bank confirmed the receiving account is closed and unpaid");
                }
                yield PaymentRail.Result.unknown("Bank transfer closure is not confirmed");
            }
            case PENDING -> new PaymentRail.Result(PaymentRail.Status.PENDING, current.id(), null, null,
                    null, null, null);
            // A timeout, unavailability, missing status, or elapsed local expiry can't prove that a deposit did not happen.
            default -> PaymentRail.Result.unknown("Waiting for bank confirmation");
        };
    }

    private PaymentRail.Result verifyCredit(RailTransactions.RailTx tx, Attempt current,
            PaymentRail.Result result, String source, boolean terminal) {
        var credit = result.bankCredit();
        String creditId = result.railReference();
        Long value = result.amount();
        String currency = result.currency();
        if (!java.util.Set.of("callback", "recovery", "operator-recheck").contains(source)
                || credit == null || current.id() == null
                || !current.id().equals(credit.assignmentId()) || !validId(creditId) || value == null || value <= 0
                || currency == null || !CURRENCY.matcher(currency).matches() || credit.creditedAt() == null
                || credit.creditedAt().isBefore(tx.createdAt().truncatedTo(ChronoUnit.SECONDS))
                || credit.creditedAt().isAfter(OffsetDateTime.now().plusMinutes(1))) {
            raise("missing_or_unmatched_bank_credit_evidence", tx);
            // Preserve recovery scheduling/attempt accounting for a still-open payment.
            return PaymentRail.Result.unknown("Bank credit awaits reconciliation");
        }
        var normalizedCreditTime = credit.creditedAt().truncatedTo(ChronoUnit.MICROS);
        boolean inWindow = normalizedCreditTime.isBefore(current.expiresAt());
        boolean exact = tx.amount() == value && tx.currency().equals(currency)
                && (result.fee() == null || (result.fee() >= 0 && result.fee() <= value));
        // Once any credit was quarantined on this account, reconciliation must resolve it before
        // fulfilling the order. This method holds the same rail row lock across all credit decisions.
        boolean pay = !terminal && inWindow && exact && !needsReview(tx.id());
        boolean canHold = !pay && tx.currency().equals(currency);
        String disposition = pay ? "checkout" : canHold ? "suspense" : "reconciliation";
        int first = db.sql("""
                INSERT INTO temporary_bank_account_credit
                  (rail, credit_id, rail_tx_id, amount, currency, credited_at, disposition)
                VALUES (:rail, :credit, :tx, :amount, :currency, :when, :disposition)
                ON CONFLICT (rail, credit_id) DO NOTHING""")
                .param("rail", tx.rail()).param("credit", creditId).param("tx", tx.id())
                .param("amount", value).param("currency", currency).param("when", normalizedCreditTime)
                .param("disposition", disposition).update();
        if (first == 0) {
            record Existing(UUID id, long amount, String currency, OffsetDateTime at) {}
            Existing recorded = db.sql("""
                    SELECT rail_tx_id, amount, currency, credited_at FROM temporary_bank_account_credit
                    WHERE rail = :rail AND credit_id = :credit""")
                    .param("rail", tx.rail()).param("credit", creditId)
                    .query((rs, row) -> new Existing(rs.getObject(1, UUID.class), rs.getLong(2), rs.getString(3),
                            rs.getObject(4, OffsetDateTime.class))).single();
            if (!recorded.id().equals(tx.id()) || recorded.amount() != value
                    || !recorded.currency().equals(currency)
                    || !recorded.at().isEqual(normalizedCreditTime)) {
                raise("bank_credit_already_bound_or_changed", tx);
            }
            return PaymentRail.Result.unknown("Bank credit already received");
        }
        if (pay) {
            return new PaymentRail.Result(PaymentRail.Status.SUCCEEDED, creditId, value, currency,
                    result.fee(), null, null);
        }
        if (canHold) {
            String suspense = "system:suspense:" + currency;
            ledger.openSystem(suspense, "suspense", currency, true);
            ledger.post(Ledger.Posting.of("temporary-bank-credit-hold", tx.rail() + ":" + creditId, "suspense",
                    java.util.List.of(Ledger.Leg.debit(ledger.clearingStripe(tx.rail(), currency, tx.purposeId()), value),
                            Ledger.Leg.credit(suspense, value))));
        }
        raise("verified_credit_not_applied_to_checkout", tx);
        return PaymentRail.Result.unknown("Bank credit is held for reconciliation");
    }
}
