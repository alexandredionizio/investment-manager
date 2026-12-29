package com.investmanager.api.quote.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Opt-in, read-only sample. No archive contents, prices or instrument names in output. */
class CotahistSampleProbe {
    @TempDir Path temp;
    @Test void compareAnnualFiles() throws Exception {
        var symbols = Set.of(System.getenv("IM_SAMPLE_SYMBOLS").trim().split(","));
        var clock = Clock.fixed(Instant.parse("2026-12-24T14:00:00Z"),ZoneOffset.UTC);
        var validator = new CotahistValidator(2000000000L,8000000,1,clock);
        var coverage = new CotahistCoverage(clock,new CotahistArchiveService(temp.toString()),"18:00","22:00");
        var before = validator.validate(Path.of(System.getenv("IM_SAMPLE_BEFORE")),2026,symbols);
        var file = Path.of(System.getenv("IM_SAMPLE_AFTER"));
        long start = System.nanoTime();
        var copy = temp.resolve("sample.zip");
        try (var in = Files.newInputStream(file); var out = Files.newOutputStream(copy)) {
            CotahistValidator.transfer(in,out,268435456);
        }
        long received = System.nanoTime();
        var after = validator.validate(copy,2026,symbols);
        long parsed = System.nanoTime();
        var result = coverage.compare(2026,before,after,false);
        long compared = System.nanoTime();
        System.out.printf("COTAHIST copyMs=%d validationMs=%d comparisonMs=%d sessions=%d/%d symbols=%d preserved=%d added=%d missing=%d corrected=%d conflicts=%d%n",
                (received-start)/1000000,(parsed-received)/1000000,(compared-parsed)/1000000,before.days().size(),
                after.days().size(),symbols.size(),result.preserved(),result.added(),result.missing(),result.corrected(),result.conflicts());
        assertEquals(217,before.days().size());
        assertEquals(244,after.days().size());
        assertEquals(41,symbols.size());
        assertEquals(8885,result.preserved());
        assertEquals(1053,result.added());
        assertEquals(0,result.missing()+result.corrected()+result.conflicts());
    }
}
