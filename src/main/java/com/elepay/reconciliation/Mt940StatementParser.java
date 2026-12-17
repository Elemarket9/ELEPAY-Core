package com.elepay.reconciliation;

import com.elepay.common.ApiException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * High-performance parser and ingestion service for SWIFT MT940 / MT942 electronic bank statements.
 * Parses Tag :20:, :25:, :28C:, :60F:, :61:, :86:, and :62F: fields, calculates SHA-256 audit hashes,
 * and persists statement batches and line items into authoritative reconciliation tables.
 */
@Service
public class Mt940StatementParser {

    private static final DateTimeFormatter DATE_FORMAT_6_DIGIT = new java.time.format.DateTimeFormatterBuilder()
            .appendValueReduced(java.time.temporal.ChronoField.YEAR, 2, 2, 2000)
            .appendPattern("MMdd").toFormatter(Locale.ROOT)
            .withResolverStyle(java.time.format.ResolverStyle.STRICT);

    // Pattern for Field 61: :61:YYMMDD[MMDD]D/C[funds_code]AmountN[trans_type]Reference[//BankReference]
    private static final Pattern FIELD_61_PATTERN = Pattern.compile(
            "^(\\d{6})(\\d{4})?(C|D|RC|RD)([A-Z])?([0-9,.]+)(?:N|F)([A-Z0-9]{3})([^/\\n\\r]+)?(?://([\\S]+))?",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern FIELD_TAG = Pattern.compile("^:[0-9]{2}[A-Z]?:");

    // Pattern for Field 60F/62F: :60F:C/D YYMMDD Currency Amount
    private static final Pattern BALANCE_PATTERN = Pattern.compile(
            "^(C|D)(\\d{6})([A-Z]{3})([0-9,.]+)",
            Pattern.CASE_INSENSITIVE
    );

    public record StatementLine(
            int lineNumber,
            LocalDate valueDate,
            LocalDate entryDate,
            String debitCreditMark,
            long amountPesewas,
            String transactionTypeCode,
            String customerReference,
            String bankReference,
            String supplementaryDetails
    ) {}

    public record ParsedStatement(
            String transactionReference,
            String accountNumber,
            String statementNumber,
            String sequenceNumber,
            String currency,
            long openingBalancePesewas,
            long closingBalancePesewas,
            LocalDate statementDate,
            List<StatementLine> lines,
            String rawSha256
    ) {}

    public record BatchIngestionResult(
            UUID batchId,
            String batchReference,
            int totalLines,
            long openingBalancePesewas,
            long closingBalancePesewas,
            String status
    ) {}

    private final JdbcClient db;
    private final org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;
    private String defaultCurrency = "GHS";

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDefaultCurrency(@org.springframework.beans.factory.annotation.Value("${elepay.reconciliation.default-currency:GHS}") String defaultCurrency) {
        if (defaultCurrency != null && !defaultCurrency.isBlank()) {
            this.defaultCurrency = defaultCurrency.trim();
        }
    }

    public Mt940StatementParser(JdbcClient db) {
        this(db, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public Mt940StatementParser(JdbcClient db,
                                @org.springframework.beans.factory.annotation.Autowired(required = false) org.springframework.jdbc.core.JdbcTemplate jdbcTemplate) {
        this.db = db;
        this.jdbcTemplate = jdbcTemplate;
    }

    public ParsedStatement parse(String mt940Content) {
        if (mt940Content == null || mt940Content.isBlank()) {
            throw new IllegalArgumentException("MT940 statement content cannot be empty");
        }

        String sha256 = calculateSha256(mt940Content);
        String[] lines = mt940Content.split("\\r?\\n");

        String transactionReference = null;
        String accountNumber = null;
        String statementNumber = "1";
        String sequenceNumber = "1";
        String currency = defaultCurrency;
        long openingBalance = 0L;
        long closingBalance = 0L;
        LocalDate statementDate = LocalDate.now();

        List<StatementLine> statementLines = new ArrayList<>();
        StatementLine currentLine = null;
        boolean inNarrative = false;
        int lineCounter = 0;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            if (line.equals("-") || line.equals("-}")) {
                currentLine = null;
                inNarrative = false;
                continue;
            }

            if (FIELD_TAG.matcher(line).find()) {
                inNarrative = false;
                if (!line.startsWith(":61:") && !line.startsWith(":86:")) {
                    currentLine = null;
                }
            } else if (inNarrative && currentLine != null) {
                String existing = currentLine.supplementaryDetails();
                currentLine = withNarrative(currentLine, existing.isEmpty() ? line : existing + "\n" + line);
                statementLines.set(statementLines.size() - 1, currentLine);
                continue;
            }

            if (line.startsWith(":20:")) {
                transactionReference = line.substring(4).trim();
            } else if (line.startsWith(":25:")) {
                accountNumber = line.substring(4).trim();
            } else if (line.startsWith(":28C:") || line.startsWith(":28:")) {
                String val = line.substring(line.indexOf(':') + 1).replace("28C:", "").replace("28:", "").trim();
                String[] parts = val.split("/");
                statementNumber = parts[0];
                if (parts.length > 1) sequenceNumber = parts[1];
            } else if (line.startsWith(":60F:") || line.startsWith(":60M:")) {
                String val = line.substring(5).trim();
                Matcher m = BALANCE_PATTERN.matcher(val);
                if (!m.matches()) {
                    throw ApiException.badRequest("invalid_statement_balance", "Malformed MT940 opening balance field");
                }
                String dOrC = m.group(1);
                statementDate = parseDate6(m.group(2));
                currency = m.group(3);
                long rawAmt = parseAmountPesewas(m.group(4));
                openingBalance = "D".equalsIgnoreCase(dOrC) ? -rawAmt : rawAmt;
            } else if (line.startsWith(":61:")) {
                lineCounter++;
                String val = line.substring(4).trim();
                Matcher m = FIELD_61_PATTERN.matcher(val);
                if (m.find()) {
                    LocalDate valDate = parseDate6(m.group(1));
                    LocalDate entryDate = m.group(2) != null ? parseDate4(valDate, m.group(2)) : valDate;
                    String dcMark = m.group(3).toUpperCase();
                    long amt = parseAmountPesewas(m.group(5));
                    String typeCode = m.group(6);
                    String custRef = m.group(7) != null ? m.group(7).trim() : null;
                    String bankRef = m.group(8) != null ? m.group(8).trim() : (custRef != null ? custRef : "REF-" + lineCounter);

                    currentLine = new StatementLine(
                            lineCounter, valDate, entryDate, dcMark, amt, typeCode, custRef, bankRef, null
                    );
                    statementLines.add(currentLine);
                } else {
                    // Flag malformed :61: line instead of silently treating as 0L valid line
                    LocalDate valDate = LocalDate.now();
                    currentLine = new StatementLine(
                            lineCounter, valDate, valDate, "C", 0L, "ERR", null, "LINE-" + lineCounter, "PARSE_ERROR: " + val
                    );
                    statementLines.add(currentLine);
                }
            } else if (line.startsWith(":86:")) {
                String narrative = line.substring(4).trim();
                if (currentLine != null && !"ERR".equals(currentLine.transactionTypeCode())) {
                    currentLine = withNarrative(currentLine, narrative);
                    statementLines.set(statementLines.size() - 1, currentLine);
                    inNarrative = true;
                }
            } else if (line.startsWith(":62F:") || line.startsWith(":62M:")) {
                String val = line.substring(5).trim();
                Matcher m = BALANCE_PATTERN.matcher(val);
                if (!m.matches()) {
                    throw ApiException.badRequest("invalid_statement_balance", "Malformed MT940 closing balance field");
                }
                String dOrC = m.group(1);
                parseDate6(m.group(2)); // Validate the closing date as well as the opening date.
                String closingCurrency = m.group(3);
                if (currency != null && !currency.equalsIgnoreCase(closingCurrency)) {
                    throw ApiException.badRequest("currency_mismatch",
                            "MT940 closing balance currency " + closingCurrency + " does not match opening currency " + currency);
                }
                currency = closingCurrency;
                long rawAmt = parseAmountPesewas(m.group(4));
                closingBalance = "D".equalsIgnoreCase(dOrC) ? -rawAmt : rawAmt;
            }
        }

        if (transactionReference == null) {
            transactionReference = "MT940-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        }
        if (accountNumber == null) {
            accountNumber = "UNKNOWN_ACC";
        }

        return new ParsedStatement(
                transactionReference, accountNumber, statementNumber, sequenceNumber,
                currency, openingBalance, closingBalance, statementDate, statementLines, sha256
        );
    }

    private static StatementLine withNarrative(StatementLine line, String narrative) {
        return new StatementLine(
                line.lineNumber(), line.valueDate(), line.entryDate(),
                line.debitCreditMark(), line.amountPesewas(), line.transactionTypeCode(),
                line.customerReference(), line.bankReference(), narrative
        );
    }

    @Transactional
    public BatchIngestionResult ingestStatement(String bankCode, String mt940Content) {
        ParsedStatement parsed = parse(mt940Content);

        // Reject statements containing malformed :61: lines
        for (StatementLine line : parsed.lines()) {
            if ("ERR".equals(line.transactionTypeCode())
                    || (line.supplementaryDetails() != null && line.supplementaryDetails().startsWith("PARSE_ERROR:"))) {
                throw ApiException.badRequest("malformed_statement_line",
                        "Malformed :61: statement line at line " + line.lineNumber());
            }
        }

        // Duplicate statement ingestion protection (SHA-256 or natural statement key)
        String normalizedBank = bankCode.toUpperCase();
        var duplicateOpt = db.sql("""
            SELECT id FROM recon_bank_statement_batch
            WHERE raw_content_sha256 = :sha256
               OR (bank_code = :bankCode AND account_number = :accNum
                   AND statement_number = :stmtNum AND COALESCE(sequence_number, '') = COALESCE(:seqNum, ''))
            LIMIT 1
        """)
                .param("sha256", parsed.rawSha256())
                .param("bankCode", normalizedBank)
                .param("accNum", parsed.accountNumber())
                .param("stmtNum", parsed.statementNumber())
                .param("seqNum", parsed.sequenceNumber())
                .query(UUID.class)
                .optional();
        if (duplicateOpt.isPresent()) {
            throw ApiException.conflict("duplicate_statement",
                    "MT940 statement has already been ingested (batch " + duplicateOpt.get() + ")");
        }

        UUID batchId = UUID.randomUUID();
        String batchRef = "BATCH-" + normalizedBank + "-" + parsed.statementNumber() + "-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        OffsetDateTime now = OffsetDateTime.now();

        db.sql("""
            INSERT INTO recon_bank_statement_batch (
                id, batch_reference, bank_code, account_number, statement_number,
                sequence_number, currency, opening_balance_pesewas, closing_balance_pesewas,
                statement_date, total_lines, matched_lines, discrepancy_lines, status,
                raw_content_sha256, created_at
            ) VALUES (
                :id, :batchRef, :bankCode, :accNum, :stmtNum,
                :seqNum, :currency, :openBal, :closeBal,
                :stmtDate, :totalLines, 0, 0, 'INGESTED',
                :sha256, :now
            )
        """)
                .param("id", batchId)
                .param("batchRef", batchRef)
                .param("bankCode", normalizedBank)
                .param("accNum", parsed.accountNumber())
                .param("stmtNum", parsed.statementNumber())
                .param("seqNum", parsed.sequenceNumber())
                .param("currency", parsed.currency())
                .param("openBal", parsed.openingBalancePesewas())
                .param("closeBal", parsed.closingBalancePesewas())
                .param("stmtDate", parsed.statementDate())
                .param("totalLines", parsed.lines().size())
                .param("sha256", parsed.rawSha256())
                .param("now", now)
                .update();

        List<StatementLine> lines = parsed.lines();
        if (jdbcTemplate != null && lines.size() > 1) {
            jdbcTemplate.batchUpdate("""
                INSERT INTO recon_statement_line (
                    id, batch_id, line_number, value_date, entry_date,
                    debit_credit_mark, amount_pesewas, transaction_type_code,
                    bank_reference, customer_reference, supplementary_details,
                    match_status, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'UNMATCHED', ?)
            """, lines, 2000, (ps, line) -> {
                ps.setObject(1, UUID.randomUUID());
                ps.setObject(2, batchId);
                ps.setInt(3, line.lineNumber());
                ps.setObject(4, line.valueDate());
                ps.setObject(5, line.entryDate());
                ps.setString(6, line.debitCreditMark());
                ps.setLong(7, line.amountPesewas());
                ps.setString(8, line.transactionTypeCode() != null ? line.transactionTypeCode() : "MSC");
                ps.setString(9, line.bankReference());
                ps.setString(10, line.customerReference());
                ps.setString(11, line.supplementaryDetails());
                ps.setObject(12, now);
            });
        } else {
            for (StatementLine line : lines) {
                UUID lineId = UUID.randomUUID();
                db.sql("""
                    INSERT INTO recon_statement_line (
                        id, batch_id, line_number, value_date, entry_date,
                        debit_credit_mark, amount_pesewas, transaction_type_code,
                        bank_reference, customer_reference, supplementary_details,
                        match_status, created_at
                    ) VALUES (
                        :id, :batchId, :lineNum, :valDate, :entryDate,
                        :dcMark, :amt, :transType,
                        :bankRef, :custRef, :details,
                        'UNMATCHED', :now
                    )
                """)
                        .param("id", lineId)
                        .param("batchId", batchId)
                        .param("lineNum", line.lineNumber())
                        .param("valDate", line.valueDate())
                        .param("entryDate", line.entryDate())
                        .param("dcMark", line.debitCreditMark())
                        .param("amt", line.amountPesewas())
                        .param("transType", line.transactionTypeCode() != null ? line.transactionTypeCode() : "MSC")
                        .param("bankRef", line.bankReference())
                        .param("custRef", line.customerReference())
                        .param("details", line.supplementaryDetails())
                        .param("now", now)
                        .update();
            }
        }

        return new BatchIngestionResult(
                batchId, batchRef, parsed.lines().size(),
                parsed.openingBalancePesewas(), parsed.closingBalancePesewas(), "INGESTED"
        );
    }

    private LocalDate parseDate6(String str) {
        try {
            return LocalDate.parse(str, DATE_FORMAT_6_DIGIT);
        } catch (Exception e) {
            throw ApiException.badRequest("invalid_statement_date", "Invalid MT940 value or balance date");
        }
    }

    private LocalDate parseDate4(LocalDate valDate, String mmdd) {
        try {
            int month = Integer.parseInt(mmdd.substring(0, 2));
            int day = Integer.parseInt(mmdd.substring(2, 4));
            int year = valDate.getYear();
            if (valDate.getMonthValue() == 1 && month == 12) {
                year -= 1;
            } else if (valDate.getMonthValue() == 12 && month == 1) {
                year += 1;
            }
            return LocalDate.of(year, month, day);
        } catch (Exception e) {
            throw ApiException.badRequest("invalid_statement_date", "Invalid MT940 entry date");
        }
    }

    private long parseAmountPesewas(String amtStr) {
        if (amtStr == null || amtStr.isBlank()) return 0L;
        String trimmed = amtStr.trim();
        String normalized;
        int lastComma = trimmed.lastIndexOf(',');
        int lastDot = trimmed.lastIndexOf('.');
        if (lastComma > lastDot) {
            normalized = trimmed.replace(".", "").replace(',', '.');
        } else {
            normalized = trimmed.replace(",", "");
        }
        return new java.math.BigDecimal(normalized)
                .multiply(java.math.BigDecimal.valueOf(100))
                .longValueExact();
    }

    private String calculateSha256(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hexString = new StringBuilder();
            for (byte b : hash) {
                String hex = Integer.toHexString(0xff & b);
                if (hex.length() == 1) hexString.append('0');
                hexString.append(hex);
            }
            return hexString.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }
}
