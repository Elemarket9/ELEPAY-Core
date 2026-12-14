package com.elepay.merchant;

import com.elepay.common.ApiException;
import com.elepay.ledger.Ledger;
import com.elepay.rails.iso20022.Iso20022MessageFactory;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Bank-standard statements of a merchant's settled (available) balance, so banks, ERPs and accounting
 * systems can import ELEPAY activity without custom work (interoperability gap P-1).
 */
@RestController
@RequestMapping("/v1/merchants/{merchantId}/statements")
class MerchantStatements {
    static final int MAX_DAYS = 93;

    private final MerchantAccess access;
    private final Ledger ledger;
    private final Iso20022MessageFactory iso;
    private final String bankBic;
    private final int maxDays;

    MerchantStatements(MerchantAccess access, Ledger ledger, Iso20022MessageFactory iso, String bankBic) {
        this(access, ledger, iso, bankBic, MAX_DAYS);
    }

    @org.springframework.beans.factory.annotation.Autowired
    MerchantStatements(MerchantAccess access, Ledger ledger, Iso20022MessageFactory iso,
                       @org.springframework.beans.factory.annotation.Value("${elepay.iso20022.bic:ELEPGHAC}") String bankBic,
                       @org.springframework.beans.factory.annotation.Value("${elepay.merchant.statements.max-days:93}") int maxDays) {
        this.access = access;
        this.ledger = ledger;
        this.iso = iso;
        this.bankBic = bankBic;
        this.maxDays = maxDays > 0 ? maxDays : MAX_DAYS;
    }

    /** ISO 20022 camt.053 for the days {@code from} to {@code to} inclusive (UTC, which is Ghana time). */
    @GetMapping(value = "/camt053", produces = MediaType.APPLICATION_XML_VALUE)
    public ResponseEntity<String> camt053(@PathVariable UUID merchantId,
                                          @RequestParam LocalDate from, @RequestParam LocalDate to) {
        access.require(merchantId, MerchantAccess.Permission.FINANCE_VIEW);
        if (to.isBefore(from)) throw ApiException.badRequest("invalid_period", "'to' must not be before 'from'");
        if (from.plusDays(maxDays).isBefore(to)) {
            throw ApiException.badRequest("period_too_long", "A statement covers at most " + maxDays + " days");
        }
        Instant start = from.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant end = to.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        String account = Ledger.code("merchant", merchantId, "available", Ledger.GHS);

        List<Ledger.Entry> entries = ledger.statement(account, start, end);
        long opening;
        long closing;
        if (entries.isEmpty()) {
            List<Ledger.Entry> before = ledger.statement(account, Instant.EPOCH, start);
            opening = before.isEmpty() ? 0 : before.get(before.size() - 1).runningBalance();
            closing = opening;
        } else {
            Ledger.Entry first = entries.get(0);
            opening = first.runningBalance() - first.amount();
            closing = entries.get(entries.size() - 1).runningBalance();
        }
        List<Iso20022MessageFactory.Camt053Entry> lines = entries.stream()
                .map(e -> new Iso20022MessageFactory.Camt053Entry(
                        e.transactionId() + ":" + e.line(),
                        Math.abs(e.amount()),
                        e.amount() >= 0 ? "CRDT" : "DBIT",
                        e.postedAt().toLocalDate().toString(),
                        e.description() != null ? e.description() : e.kind()))
                .toList();
        String statementId = "STMT-" + merchantId.toString().substring(0, 8).toUpperCase() + "-" + from + "-" + to;
        var message = iso.buildCamt053(bankBic, new Iso20022MessageFactory.Camt053Statement(
                statementId, merchantId.toString(), Ledger.GHS, opening, closing, lines));
        return ResponseEntity.ok()
                .header("Content-Disposition", "attachment; filename=\"" + statementId + ".xml\"")
                .contentType(MediaType.APPLICATION_XML)
                .body(message.payloadXml());
    }
}
