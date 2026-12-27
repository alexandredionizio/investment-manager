package com.investmanager.api.quote.service;

import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static com.investmanager.api.quote.service.B3TradingCalendar.Gap.*;
import static org.assertj.core.api.Assertions.assertThat;

class B3TradingCalendarTest {
    // Day numbers from local COTAHIST_A2020..A2026, market 010, positive close. No asset data.
    @Test void matchesEveryObservedSessionAndEveryClosureThroughNovember13() throws Exception {
        var calendar = new B3TradingCalendar();
        var dates = new HashSet<LocalDate>();
        for (String line : Files.readAllLines(Path.of("src/test/resources/im068/b3-sessions.txt"))) {
            String[] row = line.split(" ");
            for (String ordinal : row[1].split(","))
                dates.add(LocalDate.ofYearDay(Integer.parseInt(row[0]), Integer.parseInt(ordinal)));
        }
        assertThat(dates).hasSize(1712);
        LocalDate.of(2020,1,1).datesUntil(LocalDate.of(2026,11,14)).forEach(date ->
                assertThat(calendar.session(date)).as(date.toString()).isEqualTo(dates.contains(date)));
    }

    @Test void distinguishesPositiveEvidenceFromSilenceAndPendingPublication() {
        var now = Clock.fixed(Instant.parse("2026-12-28T15:00:00Z"), B3TradingCalendar.ZONE);
        var cal = new B3TradingCalendar(now, "ABCD3,SUSPENDED,2026-12-21,2026-12-23;XYZW4,NO_TRADE,2026-12-23,2026-12-23");
        var last = LocalDate.of(2026,12,23);
        assertThat(cal.lastDue(LocalDate.now(now))).isEqualTo(last);
        assertThat(cal.gap("TEST3", LocalDate.now(now))).isEqualTo(PUBLICATION_PENDING);
        assertThat(cal.gap("TEST3", last)).isEqualTo(SESSION_MISSING);
        cal.observe(2026, List.of(last, last.plusDays(1)));
        assertThat(cal.session(last.plusDays(1))).isTrue();
        assertThat(cal.gap("TEST3", last)).isEqualTo(ASSET_MISSING);
        assertThat(cal.gap("ABCD3", last)).isEqualTo(SUSPENDED);
        assertThat(cal.gap("XYZW4", last)).isEqualTo(NO_TRADE);
        cal.forget(2026);
        assertThat(cal.session(last.plusDays(1))).isFalse();
    }
}
