package com.elepay.merchanttools.accounting;

import com.elepay.common.ApiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class InvoiceQuantityStorageTest {
    private InvoiceAndQuoteService.QuoteSummary quote(InvoiceAndQuoteService service, String qty) {
        return service.createQuote(UUID.randomUUID(), "test-quote", null, "Test customer", null, null,
                LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 2),
                List.of(new InvoiceAndQuoteService.InvoiceItemCommand("Test item", new BigDecimal(qty), 1000000, 0, 0)), null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.23454", "123456789"})
    void rejectsQuantitiesThatCannotBeStoredExactly(String qty) {
        JdbcClient db = mock(JdbcClient.class);
        var service = new InvoiceAndQuoteService(db, null);
        assertThatThrownBy(() -> quote(service, qty)).isInstanceOf(ApiException.class)
                .hasMessageContaining("quantity");
        verifyNoInteractions(db);
    }

    @Test
    void invoiceRejectsNonRepresentableQuantityBeforeAnyWrites() {
        JdbcClient db = mock(JdbcClient.class);
        var service = new InvoiceAndQuoteService(db, null);
        var command = new InvoiceAndQuoteService.CreateInvoiceCommand(
                UUID.randomUUID(), "test-invoice", null, null, "Test customer", null, null,
                null, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 2), "GHS",
                List.of(new InvoiceAndQuoteService.InvoiceItemCommand("Test item", new BigDecimal("1.23454"), 1000000, 0, 0)), null);
        assertThatThrownBy(() -> service.createInvoice(command)).isInstanceOf(ApiException.class)
                .hasMessageContaining("quantity");
        verifyNoInteractions(db);
    }

    @Test
    void preservesValidDecimalQuantityIncludingInsignificantTrailingZeros() {
        JdbcClient db = mock(JdbcClient.class);
        var stmt = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
        when(db.sql(anyString())).thenReturn(stmt);
        var result = quote(new InvoiceAndQuoteService(db, null), "1.234500");
        assertThat(result.totalPesewas()).isEqualTo(1234500);
        assertThat(result.subtotalPesewas()).isEqualTo(1234500);
    }
}
