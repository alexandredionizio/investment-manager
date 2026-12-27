package com.investmanager.api.quote.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class CotahistArchiveServiceTest {
    @TempDir Path temp;

    @Test void concurrentPortfolioRequestsReadEachArchiveOnceAndReuseAcrossPeriods() throws Exception {
        writeArchive(2025, "SAPR11", "20251021", "0000000042321");
        writeArchive(2026, "SAPR11", "20261021", "0000000042421");
        var source = spy(new CotahistArchiveService(temp.toString()));
        var from = LocalDate.of(2025, 1, 1);
        var to = LocalDate.of(2026, 12, 31);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var tasks = java.util.stream.IntStream.range(0, 2).mapToObj(i -> executor.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                source.prepare(List.of("sapr11", "VALE3"), from, to);
                assertEquals(2, source.quotes("SAPR11", from, to).size());
                assertTrue(source.quotes("VALE3", from, to).isEmpty());
                return null;
            })).toList();
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (var task : tasks) task.get(10, TimeUnit.SECONDS);
        }
        assertEquals(1, source.quotes("SAPR11", from, LocalDate.of(2025, 12, 31)).size());
        verify(source).parse(any(Path.class), eq(2025), eq(Set.of("SAPR11", "VALE3")));
        verify(source).parse(any(Path.class), eq(2026), eq(Set.of("SAPR11", "VALE3")));
        verify(source, times(2)).parse(any(Path.class), anyInt(), anySet());
    }

    @Test void replacedArchiveInvalidatesCachedPricesIncludingPreviouslyMissingSymbols() throws Exception {
        writeArchive(2025, "SAPR11", "20251021", "0000000042321");
        var source = new CotahistArchiveService(temp.toString());
        var from = LocalDate.of(2025, 1, 1);
        var to = LocalDate.of(2025, 12, 31);
        source.prepare(List.of("SAPR11", "VALE3"), from, to);
        Path archive = temp.resolve("COTAHIST_A2025.ZIP");
        long oldStamp = Files.getLastModifiedTime(archive).toMillis();
        writeArchive(2025, "VALE3", "20251022", "0000000006000");
        Files.setLastModifiedTime(archive, java.nio.file.attribute.FileTime.fromMillis(oldStamp + 2000));
        source.prepare(List.of("SAPR11", "VALE3"), from, to);
        assertTrue(source.quotes("SAPR11", from, to).isEmpty());
        var quotes = source.quotes("VALE3", from, to);
        assertEquals(1, quotes.size());
        assertEquals(0, new BigDecimal("60.00").compareTo(quotes.getFirst().closePrice()));
    }

    @Test void missingYearStillRejectsPartialHistoryAfterBatchPreparation() throws Exception {
        writeArchive(2025, "SAPR11", "20251021", "0000000042321");
        var source = new CotahistArchiveService(temp.toString());
        var from = LocalDate.of(2024, 1, 1);
        var to = LocalDate.of(2025, 12, 31);
        source.prepare(List.of("SAPR11"), from, to);
        assertFalse(source.coversRequiredYears(from, to));
        assertTrue(source.quotes("SAPR11", from, to).isEmpty());
    }

    @Test void removedTemporaryArchiveWithoutPersistentStoreCannotLeavePhantomPrices() throws Exception {
        writeArchive(2025, "SAPR11", "20251021", "0000000042321");
        var source = new CotahistArchiveService(temp.toString());
        var from = LocalDate.of(2025, 1, 1);
        var to = LocalDate.of(2025, 12, 31);
        assertEquals(1, source.quotes("SAPR11", from, to).size());
        Files.move(temp.resolve("COTAHIST_A2025.ZIP"), temp.resolve("offline.zip"));
        assertTrue(source.quotes("SAPR11", from, to).isEmpty());
    }

    @Test void readsOfficialFixedWidthCloseWithoutInventingMissingPrices() throws Exception {
        writeArchive(2025, "SAPR11", "20251021", "0000000042321");
        var source = new CotahistArchiveService(temp.toString());
        var quotes = source.quotes("sapr11", LocalDate.of(2025, 10, 20), LocalDate.of(2025, 10, 30));
        assertEquals(1, quotes.size());
        assertEquals(LocalDate.of(2025, 10, 21), quotes.getFirst().date());
        assertEquals(0, new BigDecimal("423.21").compareTo(quotes.getFirst().closePrice()));
        assertTrue(source.quotes("VALE3", LocalDate.of(2025, 10, 20), LocalDate.of(2025, 10, 30)).isEmpty());
        assertFalse(source.coversRequiredYears(LocalDate.of(2024, 12, 31), LocalDate.of(2025, 1, 2)));
    }

    @Test void onlyRequestedSymbolIsReturned() throws Exception {
        writeArchive(2025, "SAPR11", "20251021", "0000000042321");
        var source = new CotahistArchiveService(temp.toString());
        assertTrue(source.coversRequiredYears(LocalDate.of(2025, 1, 1), LocalDate.of(2025, 12, 31)));
        assertTrue(source.quotes("VALE3", LocalDate.of(2025, 1, 1), LocalDate.of(2025, 12, 31)).isEmpty());
        assertEquals(1, source.quotes("SAPR11", LocalDate.of(2025, 1, 1), LocalDate.of(2025, 12, 31)).size());
    }

    @Test void missingOrCorruptedArchiveDoesNotGenerateSyntheticReturns() throws Exception {
        Files.writeString(temp.resolve("COTAHIST_A2025.ZIP"), "bad archive");
        var source = new CotahistArchiveService(temp.toString());
        assertFalse(source.coversRequiredYears(LocalDate.of(2025, 1, 1), LocalDate.of(2025, 12, 31)));
        var failure = assertThrows(com.investmanager.api.valuation.ValuationUnavailableException.class,
                () -> source.quotes("VALE3", LocalDate.of(2025, 1, 1), LocalDate.of(2025, 12, 31)));
        assertTrue(failure.getMessage().contains("COTAHIST 2025"));
        assertTrue(failure.getMessage().contains("VALE3"));
    }

    @Test void ignoresNonstandardLengthInUnrelatedTickerButKeepsValidTargetQuotes() throws Exception {
        try (var zip = new ZipOutputStream(Files.newOutputStream(temp.resolve("COTAHIST_A2026.ZIP")))) {
            zip.putNextEntry(new ZipEntry("COTAHIST_A2026.TXT"));
            var target = " ".repeat(245).toCharArray();
            put(target, 0, "01"); put(target, 2, "20260821"); put(target, 12, String.format("%-12s", "KNSC11"));
            put(target, 24, "010"); put(target, 108, "0000000009000"); put(target, 210, "0000001");
            var other = target.clone();
            put(other, 12, String.format("%-12s", "FR0T5L"));
            String content = "00" + " ".repeat(243) + "\n"
                    + new String(target) + "\n" + new String(other) + "X\n"
                    + "99" + " ".repeat(243) + "\n";
            zip.write(content.getBytes(StandardCharsets.ISO_8859_1));
            zip.closeEntry();
        }
        var source = new CotahistArchiveService(temp.toString());
        var quotes = source.quotes("KNSC11", LocalDate.of(2026, 1, 1), LocalDate.of(2026, 12, 31));
        assertEquals(1, quotes.size());
        assertEquals(LocalDate.of(2026, 8, 21), quotes.getFirst().date());
        assertEquals(0, new BigDecimal("90.00").compareTo(quotes.getFirst().closePrice()));
    }

    @Test void refusesMalformedTargetQuoteRatherThanInventingPrice() throws Exception {
        try (var zip = new ZipOutputStream(Files.newOutputStream(temp.resolve("COTAHIST_A2026.ZIP")))) {
            zip.putNextEntry(new ZipEntry("COTAHIST_A2026.TXT"));
            var row = " ".repeat(245).toCharArray();
            put(row, 0, "01"); put(row, 2, "20260821");
            put(row, 12, String.format("%-12s", "KNSC11"));
            String content = "00" + " ".repeat(243) + "\n"
                    + new String(row) + "X\n" + "99" + " ".repeat(243) + "\n";
            zip.write(content.getBytes(StandardCharsets.ISO_8859_1));
            zip.closeEntry();
        }
        var source = new CotahistArchiveService(temp.toString());
        var failure = assertThrows(com.investmanager.api.valuation.ValuationUnavailableException.class,
                () -> source.quotes("KNSC11", LocalDate.of(2026, 1, 1), LocalDate.of(2026, 12, 31)));
        assertTrue(failure.getMessage().contains("KNSC11"));
    }

    @Test void findsLastAvailableYearAndSeesOtherInstrumentsWithoutTreatingSilenceAsClosure() throws Exception {
        writeArchive(2023, "IVVB11", "20231228", "0000000048320");
        writeArchive(2025, "VALE3", "20250821", "0000000005000");
        var source = new CotahistArchiveService(temp.toString());
        var latest = source.latest(java.util.List.of("IVVB11"), LocalDate.MIN, LocalDate.of(2026,12,29));
        assertEquals(LocalDate.of(2023,12,28), latest.get("IVVB11").date());
        assertEquals(B3TradingCalendar.Gap.ASSET_MISSING,
                source.calendar().gap("IVVB11", LocalDate.of(2025,8,21)));
        assertEquals(B3TradingCalendar.Gap.SESSION_MISSING,
                source.calendar().gap("IVVB11", LocalDate.of(2025,8,22)));
    }

    private void writeArchive(int year, String symbol, String date, String price) throws IOException {
        try (var zip = new ZipOutputStream(Files.newOutputStream(temp.resolve("COTAHIST_A" + year + ".ZIP")))) {
            zip.putNextEntry(new ZipEntry("COTAHIST_A" + year + ".TXT"));
            var row = " ".repeat(245).toCharArray();
            put(row, 0, "01"); put(row, 2, date); put(row, 10, "02");
            put(row, 12, String.format("%-12s", symbol)); put(row, 24, "010");
            put(row, 108, price); put(row, 210, "0000001");
            String file = "00" + " ".repeat(243) + "\n" + new String(row) + "\n"
                    + "99" + " ".repeat(243) + "\n";
            zip.write(file.getBytes(StandardCharsets.ISO_8859_1));
            zip.closeEntry();
        }
    }
    private void put(char[] row, int pos, String value) {
        for (int i = 0; i < value.length(); i++) row[pos + i] = value.charAt(i);
    }
}
