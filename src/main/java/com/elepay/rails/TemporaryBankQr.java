package com.elepay.rails;

import com.elepay.common.qr.EmvcoQr;
import com.elepay.ledger.Ledger;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** Restricts the optional issuer response to one dynamic Ghana EMV merchant-presented payment. */
final class TemporaryBankQr {
    private static final Pattern PRINTABLE = Pattern.compile("[ -~]{1,512}");
    private static final Pattern AMOUNT = Pattern.compile("[0-9]+(?:\\.[0-9]{1,2})?");
    private static final Pattern LINK = Pattern.compile("(?i)://|(?:https?|mailto|javascript|data|tel|ftp|intent):|www\\.");
    private static final Pattern MCC = Pattern.compile("[0-9]{4}");
    private static final Set<String> SUPPORTED_FIELDS = Set.of(
            "00", "01", "26", "52", "53", "54", "58", "59", "60", "61", "62", "63", "64");

    private TemporaryBankQr() {}

    static String validate(TemporaryBankAccountRail.Assignment assignment, long amount, String currency) {
        var qr = assignment.qr();
        if (qr == null || amount <= 0 || !Ledger.GHS.equals(currency) || !currency.equals(qr.currency())
                || qr.amount() != amount || !Objects.equals(assignment.id(), qr.assignmentId())
                || !Objects.equals(assignment.accountNumber(), qr.accountNumber())
                || qr.expiresAt() == null || !qr.expiresAt().isEqual(assignment.expiresAt())) return null;
        String payload = qr.payload();
        if (payload == null || payload.length() > 512 || !payload.startsWith("000201")
                || !PRINTABLE.matcher(payload).matches() || LINK.matcher(payload).find()) return null;
        var emv = EmvcoQr.decode(payload);
        if (!emv.valid() || !EmvcoQr.POINT_DYNAMIC.equals(emv.pointOfInitiation())
                || !EmvcoQr.DEFAULT_CURRENCY_GHS.equals(emv.currency()) || !EmvcoQr.DEFAULT_COUNTRY.equals(emv.countryCode())
                || emv.amount() == null || emv.amount().length() > 13 || !AMOUNT.matcher(emv.amount()).matches()
                || !validText(emv.merchantName(), 25) || !validText(emv.merchantCity(), 15)
                || emv.merchantCategoryCode() == null || !MCC.matcher(emv.merchantCategoryCode()).matches()
                // Support only the existing tag-26 profile and one destination; no surcharge fields.
                || !SUPPORTED_FIELDS.containsAll(emv.tags().keySet())) return null;
        var merchant = EmvcoQr.parseTlv(emv.merchantAccountInfo()); // Strictly parsed by decode first.
        if (!validText(merchant.get("00"), 32) || emv.merchantCode() == null || emv.merchantCode().isBlank()) return null;
        return BigDecimal.valueOf(amount, 2).compareTo(new BigDecimal(emv.amount())) == 0 ? payload : null;
    }

    private static boolean validText(String text, int max) {
        return text != null && !text.isBlank() && text.length() <= max;
    }

    static String fingerprint(String payload) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(payload.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 not available", impossible);
        }
    }
}
