package com.elepay.reconciliation;

import com.elepay.common.ApiException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class Mt940StatementParserHardeningTest {

    @Test
    void rejectsInvalidCalendarDate() {
        Mt940StatementParser parser = new Mt940StatementParser(null, null);
        assertThatThrownBy(() -> parser.parse("""
                :20:REFDATE
                :25:1010203040
                :28C:00001/001
                :60F:C260230GHS1000,00
                :62F:C260301GHS1000,00
                """)).isInstanceOf(ApiException.class);
    }

    @Test
    void rejectsClosingBalanceCurrencyMismatch() {
        Mt940StatementParser parser = new Mt940StatementParser(null, null);
        String mt940 = """
                :20:REF123
                :25:1010203040
                :28C:00001/001
                :60F:C260101GHS1000,00
                :61:2601010101C100,00NTRFNONREF//REF1
                :62F:C260101USD1100,00
                """;
        assertThatThrownBy(() -> parser.parse(mt940))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("does not match opening currency");
    }

    @Test
    void rejectsFractionalPesewasViaLongValueExact() {
        Mt940StatementParser parser = new Mt940StatementParser(null, null);
        String mt940 = """
                :20:REF124
                :25:1010203040
                :28C:00002/001
                :60F:C260101GHS1000,005
                :62F:C260101GHS1000,005
                """;
        assertThatThrownBy(() -> parser.parse(mt940))
                .isInstanceOf(ArithmeticException.class);
    }

    @Test
    void parsesEuropeanThousandsAndDecimalCommaCorrectly() {
        Mt940StatementParser parser = new Mt940StatementParser(null, null);
        String mt940 = """
                :20:REF125
                :25:1010203040
                :28C:00003/001
                :60F:C260101GHS1.234,56
                :62F:C260101GHS1.234,56
                """;
        var parsed = parser.parse(mt940);
        assertThat(parsed.openingBalancePesewas()).isEqualTo(123456L);
        assertThat(parsed.closingBalancePesewas()).isEqualTo(123456L);
    }
    @Test
    void preservesMultilineTransactionNarrative() {
        var parser = new Mt940StatementParser(null, null);
        var parsed = parser.parse("""
                :20:TEST-STATEMENT
                :25:TEST-ACCOUNT
                :28C:00004/001
                :60F:C260101GHS100,00
                :61:260101C10,00NTRFORDER1//BANK1
                :86:Invoice A
                Second narrative line
                - reference continuation
                :61:260101D5,00NTRFORDER2//BANK2
                :86:Refund B
                :62F:C260101GHS105,00
                """);
        assertThat(parsed.lines()).hasSize(2);
        assertThat(parsed.lines().get(0).supplementaryDetails()).isEqualTo("Invoice A\nSecond narrative line\n- reference continuation");
        assertThat(parsed.lines().get(1).supplementaryDetails()).isEqualTo("Refund B");
    }

    @Test
    void doesNotReplaceTransactionNarrativeWithStatementSummary() {
        var parser = new Mt940StatementParser(null, null);
        var parsed = parser.parse("""
                :20:TEST-SUMMARY
                :25:TEST-ACCOUNT
                :28C:00006/001
                :60F:C260101GHS100,00
                :61:260101C10,00NTRFORDER1//BANK1
                :86:Invoice A
                :62F:C260101GHS110,00
                :86:Statement summary
                """);
        assertThat(parsed.lines().get(0).supplementaryDetails()).isEqualTo("Invoice A");
    }

    @Test
    void rejectsInvalidClosingBalanceDate() {
        var parser = new Mt940StatementParser(null, null);
        assertThatThrownBy(() -> parser.parse("""
                :20:TEST-DATE
                :25:TEST-ACCOUNT
                :28C:00005/001
                :60F:C260201GHS100,00
                :62F:C260230GHS100,00
                """)).isInstanceOf(ApiException.class)
                .hasMessageContaining("Invalid MT940");
    }
    @Test
    void malformedLineRetainsParseErrorAndIsStillRejectedBeforeDatabaseAccess() {
        var parser = new Mt940StatementParser(null, null);
        String statement = """
                :20:TEST-MALFORMED
                :25:TEST-ACCOUNT
                :60F:C260101GHS100,00
                :61:INVALID
                :86:Some details
                Continuation
                :62F:C260101GHS100,00
                """;
        var parsed = parser.parse(statement);
        assertThat(parsed.lines().get(0).transactionTypeCode()).isEqualTo("ERR");
        assertThat(parsed.lines().get(0).supplementaryDetails()).startsWith("PARSE_ERROR:");
        assertThatThrownBy(() -> parser.ingestStatement("TEST", statement))
                .isInstanceOf(ApiException.class).hasMessageContaining("Malformed :61:");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "'INVALID','C260101GHS110,00'",
            "'C260101GHS100,00','INVALID'",
            "'C260101GHS100,00TRAILING','C260101GHS110,00'",
            "'C260101GHS100,00','C260101GHS110,00TRAILING'"
    })
    void rejectsPresentButMalformedBalanceFields(String opening, String closing) {
        var parser = new Mt940StatementParser(null, null);
        String statement = """
                :20:TEST-BALANCE
                :25:TEST-ACCOUNT
                :60F:%s
                :61:260101C10,00NTRFORDER1//BANK1
                :62F:%s
                """.formatted(opening, closing);
        assertThatThrownBy(() -> parser.ingestStatement("TEST", statement))
                .isInstanceOf(ApiException.class).hasMessageContaining("balance");
    }
}
