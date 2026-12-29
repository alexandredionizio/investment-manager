package com.investmanager.api.quote.service;

import com.investmanager.api.valuation.FinancialCalendar;

import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Equity sessions in São Paulo. A positive observation overrides the schedule.
 * A missing archive row can never cancel a scheduled session. */
public final class B3TradingCalendar {
    public static final ZoneId ZONE = ZoneId.of("America/Sao_Paulo");
    public enum Gap { PUBLICATION_PENDING, SESSION_MISSING, ASSET_MISSING, NO_TRADE, SUSPENDED }
    private record Event(LocalDate start, LocalDate end, Gap kind) {}
    private final Map<String, List<Event>> events = new HashMap<>();
    private final Map<Integer, Set<LocalDate>> observed = new ConcurrentHashMap<>();
    private static final Map<Integer, Set<LocalDate>> CLOSURES = new ConcurrentHashMap<>();
    private final Clock clock;

    public B3TradingCalendar() { this(Clock.system(ZONE), ""); }

    // Optional confirmed notices only. Absence of a quote does not establish a suspension.
    public B3TradingCalendar(Clock clock, String notices) {
        this.clock = clock.withZone(ZONE);
        for (String notice : notices.split(";")) {
            if (notice.isBlank()) continue;
            var parts = notice.strip().split(",");
            if (parts.length != 4) throw new IllegalArgumentException("Aviso de negociação B3 inválido");
            var kind = Gap.valueOf(parts[1]);
            var start = LocalDate.parse(parts[2]);
            var end = LocalDate.parse(parts[3]);
            if (end.isBefore(start) || kind != Gap.NO_TRADE && kind != Gap.SUSPENDED)
                throw new IllegalArgumentException("Período ou evento B3 inválido");
            events.computeIfAbsent(parts[0], ignored -> new ArrayList<>()).add(new Event(start, end, kind));
        }
    }

    private static Set<LocalDate> closures(int year) {
        var easter = FinancialCalendar.easter(year);
        var last = LocalDate.of(year, 12, 31);
        while (last.getDayOfWeek().getValue() > 5) last = last.minusDays(1);
        var days = new HashSet<>(List.of(easter.minusDays(48), easter.minusDays(47),
                easter.minusDays(2), easter.plusDays(60), last));
        for (int md : new int[]{101, 421, 501, 907, 1012, 1102, 1115, 1224, 1225})
            days.add(LocalDate.of(year, md / 100, md % 100));
        if (year < 2022) {
            days.add(LocalDate.of(year, 1, 25));
            if (year != 2020) days.add(LocalDate.of(year, 7, 9));
        }
        if (year >= 2024 || year >= 2004 && year < 2022 && year != 2020)
            days.add(LocalDate.of(year, 11, 20));
        return Set.copyOf(days);
    }

    void observe(int year, Collection<LocalDate> dates) {
        observed.computeIfAbsent(year, ignored -> ConcurrentHashMap.newKeySet()).addAll(dates);
    }

    void forget(int year) { observed.remove(year); }

    void replace(int year, Collection<LocalDate> dates) {
        Set<LocalDate> replacement = ConcurrentHashMap.newKeySet();
        replacement.addAll(dates);
        observed.put(year, replacement);
    }

    private boolean observed(LocalDate date) {
        return observed.getOrDefault(date.getYear(), Set.of()).contains(date);
    }

    public boolean session(LocalDate date) {
        return observed(date) || date.getDayOfWeek().getValue() <= 5
                && !CLOSURES.computeIfAbsent(date.getYear(), B3TradingCalendar::closures).contains(date);
    }

    public LocalDate previousOrSame(LocalDate date) {
        while (!session(date)) date = date.minusDays(1);
        return date;
    }

    public LocalDate firstOnOrAfter(LocalDate date) {
        while (!session(date)) date = date.plusDays(1);
        return date;
    }

    // Without a confirmed publication, today's session is pending until the date rolls over.
    public LocalDate lastDue(LocalDate through) {
        var today = LocalDate.now(clock);
        var limit = observed(today) ? today : today.minusDays(1);
        return previousOrSame(through.isBefore(limit) ? through : limit);
    }

    public Gap gap(String ticker, LocalDate date) {
        for (var event : events.getOrDefault(ticker, List.of()))
            if (!date.isBefore(event.start()) && !date.isAfter(event.end())) return event.kind();
        if (observed(date)) return Gap.ASSET_MISSING;
        return date.isAfter(lastDue(date)) ? Gap.PUBLICATION_PENDING : Gap.SESSION_MISSING;
    }
}
