package com.investmanager.api.b3import;

import com.investmanager.api.asset.AssetType;
import com.investmanager.api.asset.discovery.BrapiCatalogClient;
import com.investmanager.api.asset.discovery.InstrumentEvidence;
import com.investmanager.api.asset.discovery.InstrumentException;
import com.investmanager.api.portfolio.Portfolio;
import com.investmanager.api.portfolio.repository.PortfolioRepository;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.server.ResponseStatusException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class B3AutomaticRegistrationServiceTest {
    private final B3SpreadsheetPreviewService previews = mock(B3SpreadsheetPreviewService.class);
    private final PortfolioRepository portfolios = mock(PortfolioRepository.class);
    private final BrapiCatalogClient catalog = mock(BrapiCatalogClient.class);
    private final B3AutomaticRegistrationService.Writer writer = mock(B3AutomaticRegistrationService.Writer.class);
    private final B3AutomaticRegistrationService service = new B3AutomaticRegistrationService(previews, portfolios, catalog, writer);
    private final MockMultipartFile file = new MockMultipartFile("file", "b3.xlsx", "application/octet-stream", new byte[]{1});

    private B3PreviewRow row(int line, String ticker, String institution) {
        return new B3PreviewRow(line, LocalDate.of(2026, 8, 1), "Compra", "Mercado a Vista", null,
                institution, ticker, BigDecimal.ONE, BigDecimal.TEN, BigDecimal.TEN, List.of(), List.of());
    }
    private void authorized() { when(portfolios.findByIdAndUserId(9L, 2L)).thenReturn(Optional.of(mock(Portfolio.class))); }

    @Test void deduplicatesTickerAndInstitutionAndRegistersWithTrustedEvidence() {
        authorized();
        when(previews.preview(file)).thenReturn(new B3PreviewResponse("b3.xlsx", 2, 2, 0,
                List.of(row(2,"ITUB4","XP"),row(3,"ITUB4","XP"))));
        var evidence = new InstrumentEvidence("ITUB4","Itau", AssetType.STOCK,"B3",null,List.of(),"BRAPI",true);
        when(catalog.confirm("ITUB4")).thenReturn(evidence);
        var written = new B3AutomaticRegistrationService.Result(1,1,0,0,List.of(),2,0,0);
        when(writer.register(anyMap(),anySet(),anyList(),eq(2))).thenReturn(written);
        var expected = new B3AutomaticRegistrationService.Result(1,1,0,0,List.of(),2,1,1);
        assertEquals(expected, service.prepare(file,9L,2L,0));
        verify(catalog,times(1)).confirm("ITUB4");
        verify(writer).register(Map.of("ITUB4",evidence),Set.of("XP"),List.of(),2);
    }

    @Test void unsupportedSymbolsRemainExplicitAndCannotBecomeFabricatedAssets() {
        authorized();
        when(previews.preview(file)).thenReturn(new B3PreviewResponse("b3.xlsx",1,1,0,
                List.of(row(2,"ABCB2F","XP"))));
        when(catalog.confirm("ABCB2F")).thenThrow(InstrumentException.ineligible());
        when(writer.register(eq(Map.of()), eq(Set.of("XP")), eq(List.of("ABCB2F")), eq(1)))
                .thenReturn(new B3AutomaticRegistrationService.Result(0, 1, 0, 0,
                        List.of("ABCB2F"), 1, 0, 0));
        var result = service.prepare(file,9L,2L,0);
        assertEquals(List.of("ABCB2F"), result.unresolvedTickers());
        assertEquals(0, result.createdAssets());
        verify(writer).register(eq(Map.of()),eq(Set.of("XP")),eq(List.of("ABCB2F")),eq(1));
    }

    @Test void catalogOutageIdentifiesTheTickerWithoutSavingPartialBatch() {
        authorized();
        when(previews.preview(file)).thenReturn(new B3PreviewResponse("b3.xlsx",1,1,0,
                List.of(row(2,"BARI11","XP"))));
        when(catalog.confirm("BARI11")).thenThrow(new InstrumentException(503,
                "INSTRUMENT_CATALOG_UNAVAILABLE", "Serviço temporariamente indisponível"));
        var error = assertThrows(InstrumentException.class, () -> service.prepare(file,9L,2L,0));
        assertEquals(503, error.status());
        assertTrue(error.getMessage().contains("BARI11"));
        verifyNoInteractions(writer);
    }

    @Test void ambiguousIdentityIsReportedWithoutCreatingAnAsset() {
        authorized();
        when(previews.preview(file)).thenReturn(new B3PreviewResponse("b3.xlsx",1,1,0,
                List.of(row(2,"BARI11","XP"))));
        when(catalog.confirm("BARI11")).thenThrow(InstrumentException.ambiguous());
        when(writer.register(eq(Map.of()), eq(Set.of("XP")), eq(List.of("BARI11")), eq(1)))
                .thenReturn(new B3AutomaticRegistrationService.Result(0,1,0,0,List.of("BARI11"),1,0,0));
        assertEquals(List.of("BARI11"), service.prepare(file,9L,2L,0).unresolvedTickers());
    }

    @Test void rejectsInvalidFileWithoutAnyRegistration() {
        authorized();
        when(previews.preview(file)).thenReturn(new B3PreviewResponse("b3.xlsx",1,0,1,List.of()));
        assertThrows(ResponseStatusException.class,() -> service.prepare(file,9L,2L,0));
        verifyNoInteractions(catalog,writer);
    }

    @Test void refusesAnotherUsersPortfolioBeforeFileProcessing() {
        assertThrows(ResponseStatusException.class,() -> service.prepare(file,9L,2L,0));
        verifyNoInteractions(previews,catalog,writer);
    }
}
