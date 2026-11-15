package com.investmanager.api.valuation;

import org.junit.jupiter.api.Test;
import java.time.LocalDate;
import static org.junit.jupiter.api.Assertions.*;

class TreasuryHistoricalCsvProviderTest {
    private static final String SAMPLE = "Tipo Titulo;Data Vencimento;Data Base;PU Base Manha\n" +
            "Tesouro Prefixado;01/01/2029;03/11/2026;845,50\n" +
            "Tesouro Prefixado;01/01/2029;04/11/2026;846,70\n" +
            "Tesouro Selic;01/01/2029;04/11/2026;15000,00\n" +
            "Tesouro Prefixado;01/01/2030;04/11/2026;900,00\n";

    @Test void acceptsOfficialAccentedColumnNamesAndBom() {
        var csv = "\uFEFFTipo Título;Data Vencimento;Data Base;PU Base Manhã\n" +
                "Tesouro Selic;01/01/2029;13/11/2026;17.500,25\n";
        TreasuryHistoricalCsvProvider.validateOfficialHeader(csv);
        var quotes = TreasuryHistoricalCsvProvider.parseHistory(csv, "Tesouro Selic",
                LocalDate.of(2029, 1, 1), LocalDate.of(2026, 11, 12), LocalDate.of(2026, 11, 15));
        assertEquals(1, quotes.size());
        assertEquals(0, new java.math.BigDecimal("17500.25").compareTo(quotes.getFirst().closePrice()));
    }

    @Test void rejectsHtmlResponseInsteadOfCachingItAsOfficialPrices() {
        assertThrows(ValuationUnavailableException.class,
                () -> TreasuryHistoricalCsvProvider.validateOfficialHeader("<html>unavailable</html>"));
    }

    @Test void selectsOfficialBasePuOnlyForExactTitleMaturityAndDates() {
        var quotes = TreasuryHistoricalCsvProvider.parseHistory(SAMPLE, "Tesouro Prefixado",
                LocalDate.of(2029, 1, 1), LocalDate.of(2026, 11, 4), LocalDate.of(2026, 11, 5));
        assertEquals(2, quotes.size()); // includes seven-day lookback for previous close
        assertEquals("846.70", quotes.get(1).closePrice().toPlainString());
        assertEquals(LocalDate.of(2026,11,4), quotes.get(1).date());
    }
    @Test void rejectsConflictingOfficialPuForSameTitleAndDate() {
        var bad = SAMPLE + "Tesouro Prefixado;01/01/2029;04/11/2026;847,70\n";
        assertThrows(ValuationUnavailableException.class, () -> TreasuryHistoricalCsvProvider.parseHistory(
                bad, "Tesouro Prefixado", LocalDate.of(2029,1,1),
                LocalDate.of(2026,11,4), LocalDate.of(2026,11,5)));
    }
    @Test void returnsEmptyWhenOfficialTitleMaturityDoesNotExist() {
        assertTrue(TreasuryHistoricalCsvProvider.parseHistory(SAMPLE, "Tesouro Prefixado",
                LocalDate.of(2035,1,1), LocalDate.of(2026,11,4), LocalDate.of(2026,11,5)).isEmpty());
    }
}
