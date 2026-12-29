package com.investmanager.api.quote.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static com.investmanager.api.quote.service.CotahistAdminIntegrationTest.*;

class CotahistValidatorTest {
    @TempDir Path dir;
    final Clock clock = Clock.fixed(Instant.parse("2025-02-01T12:00:00Z"), ZoneOffset.UTC);
    final CotahistValidator validator = new CotahistValidator(2048,2,1,clock);
    static final String TXT = "COTAHIST_A2025.TXT";

    private CotahistValidator.Data read(byte[] bytes) throws Exception {
        return validator.validate(Files.write(dir.resolve("file.zip"),bytes),2025,Set.of("TEST3"));
    }

    @Test void rejectsTraversalWrongYearTruncationCrcInvalidDatesAndFactor() throws Exception {
        var row = line("20250102",1000);
        var bytes = zip(TXT,HEADER,row,TRAILER);
        assertEquals(1,read(bytes).days().size());
        assertThrows(Exception.class, () -> read(Arrays.copyOf(bytes,bytes.length-2)));
        var corrupt = bytes.clone();
        corrupt[corrupt.length - 22 - TXT.length() - 46 + 16] ^= 1;
        assertThrows(Exception.class, () -> read(corrupt));
        for (var name : List.of("../"+TXT, "COTAHIST_A2024.TXT", "a.exe"))
            assertThrows(IllegalArgumentException.class, () -> read(zip(name,HEADER,row,TRAILER)));
        for (var bad : List.of("01",line("20240102",1000),line("20250104",1000),line("20250102",0),
                row.substring(0,210)+"0000000"+row.substring(217)))
            assertThrows(IllegalArgumentException.class, () -> read(zip(TXT,HEADER,bad,TRAILER)));
        assertThrows(java.time.DateTimeException.class, () -> read(zip(TXT,HEADER,line("20250230",10),TRAILER)));
        assertThrows(IllegalArgumentException.class, () -> read(zip(TXT,HEADER,row,row,TRAILER)));
        assertThrows(IllegalArgumentException.class, () -> read(zip(TXT,HEADER,row,TRAILER,row)));
        assertThrows(IllegalArgumentException.class, () -> read(zip(TXT,HEADER,"x".repeat(1500),TRAILER)));
    }

    @Test void equalSizesAreNotIdentityAndCoverageLossNeedsRestoration() throws Exception {
        var one = Files.writeString(dir.resolve("a.zip"), "123");
        var two = Files.writeString(dir.resolve("b.zip"), "124");
        assertNotEquals(CotahistValidator.digest(one),CotahistValidator.digest(two));
        var first = read(zip(TXT,HEADER,line("20250102",1200),TRAILER));
        var other = read(zip(TXT,HEADER,line("20250103",1200),TRAILER));
        var conflicting = read(zip(TXT,HEADER,line("20250102",1200),line("20250102",1000),
                TRAILER.substring(0,41)+"2"));
        var coverage = new CotahistCoverage(clock,new CotahistArchiveService(dir.toString()),"18:00","22:00");
        assertEquals("Importação bloqueada",coverage.compare(2025,first,other,false).verdict());
        assertEquals("Apto com ressalvas",coverage.compare(2025,first,other,true).verdict());
        assertEquals(1,coverage.compare(2025,first,conflicting,false).conflicts());
        assertEquals("Importação bloqueada",coverage.compare(2025,first,conflicting,false).verdict());
    }

    @Test void publicationWindowAndWeekend() {
        var sessions = new TreeSet<>(Set.of(LocalDate.of(2025,1,2)));
        var service = new CotahistArchiveService(dir.toString());
        for (var entry : Map.of("2025-01-03T20:00:00Z","Atualizado","2025-01-03T22:00:00Z","Aguardando publicação",
                "2025-01-04T02:00:00Z","Desatualizado","2025-01-05T12:00:00Z","Desatualizado").entrySet()) {
            var now = Clock.fixed(Instant.parse(entry.getKey()),ZoneOffset.UTC);
            var calendar = new CotahistCoverage(now,service,"18:00","22:00");
            assertEquals(entry.getValue(),calendar.summary(2025,sessions).status());
            assertEquals("Indisponível",calendar.summary(2025,new TreeSet<>()).status());
        }
        sessions.add(LocalDate.of(2025,1,3));
        var weekend = Clock.fixed(Instant.parse("2025-01-05T12:00:00Z"),ZoneOffset.UTC);
        assertEquals("Atualizado",new CotahistCoverage(weekend,service,"18:00","22:00").summary(2025,sessions).status());
    }

    @Test void holidayAndFirstSessionOfYearDoNotRequireAnUnpublishedClose() {
        var service = new CotahistArchiveService(dir.toString());
        var through = LocalDate.of(2026,12,23);
        var sessions = new TreeSet<LocalDate>();
        LocalDate.of(2026,1,1).datesUntil(through.plusDays(1))
                .filter(service.calendar()::session).forEach(sessions::add);
        for (String instant : List.of("2026-12-25T02:00:00Z", "2026-12-26T02:00:00Z",
                "2026-12-27T12:00:00Z", "2026-12-28T18:00:00Z")) {
            var now = Clock.fixed(Instant.parse(instant), ZoneOffset.UTC);
            var summary = new CotahistCoverage(now,service,"18:00","22:00").summary(2026,sessions);
            assertEquals(through, summary.expected());
            assertEquals("Atualizado", summary.status());
        }
        var jan = Clock.fixed(Instant.parse("2026-01-02T14:00:00Z"), ZoneOffset.UTC);
        assertNull(new CotahistCoverage(jan,service,"18:00","22:00").summary(2026,new TreeSet<>()).expected());
    }

    @Test void reportsTheYearAndRejectsEmptyOrOversizedInputs() throws Exception {
        var wrong = zip("COTAHIST_A2024.TXT",HEADER, line("20250102",1200), TRAILER);
        var reason = assertThrows(IllegalArgumentException.class, () -> read(wrong)).getMessage();
        assertTrue(reason.contains("2024") && reason.contains("2025"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> read(new byte[0])).getMessage().contains("vazio"));
        assertThrows(IllegalArgumentException.class, () -> CotahistValidator.transfer(
                new java.io.ByteArrayInputStream(wrong), java.io.OutputStream.nullOutputStream(), wrong.length-1));
        assertThrows(IllegalArgumentException.class, () -> read(zip(TXT, HEADER, TRAILER.replace("00001","00000"))));
        var row = line("20250102",1200);
        assertThrows(IllegalArgumentException.class, () -> read(zip(TXT, HEADER, row, row, row, TRAILER)));
        var limited = new CotahistValidator(512,2,1,clock);
        var path = Files.write(dir.resolve("larger.zip"),zip(TXT,HEADER,row,TRAILER));
        assertThrows(IllegalArgumentException.class, () -> limited.validate(path,2025,Set.of("TEST3")));
    }

    @Test void legacyTrailerIncludesBothControlLinesOnlyOnObservedYears() throws Exception {
        var header = HEADER.replace("2025","2024");
        var end = TRAILER.replace("2025","2024");
        var row = line("20240102",1200);
        for (int n : List.of(2,3,4)) {
            var zip = zip("COTAHIST_A2024.TXT", header, row, end.substring(0,41) + n);
            var path = Files.write(dir.resolve("legacy.zip"),zip);
            if (n == 3) assertEquals(1,validator.validate(path,2024,Set.of("TEST3")).days().size());
            else assertThrows(IllegalArgumentException.class, () -> validator.validate(path,2024,Set.of("TEST3")));
        }
        assertThrows(IllegalArgumentException.class, () -> read(zip(TXT,HEADER,line("20250102",1200),
                TRAILER.substring(0,41) + "3")));
    }

    @Test void unrelatedZeroProvidesNeitherPriceNorTradingDay() throws Exception {
        var unrelated = line("20250103",0).replace("TEST3","ZERO3");
        var data = read(zip(TXT,HEADER,line("20250102",1200),unrelated,TRAILER.substring(0,41)+"2"));
        assertEquals(Set.of(LocalDate.of(2025,1,2)),data.days());
        assertEquals(Set.of("TEST3"),data.prices().keySet());
        assertThrows(IllegalArgumentException.class, () -> read(zip(TXT,HEADER,unrelated,TRAILER)));
        assertThrows(IllegalArgumentException.class, () -> read(zip(TXT,HEADER,line("20250103",0),TRAILER)));
    }
}
