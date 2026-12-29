package com.investmanager.api.quote.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

@Component
class CotahistCoverage {
    private final Clock clock;
    private final LocalTime close, publication;
    private final B3TradingCalendar calendar;

    CotahistCoverage(Clock clock, CotahistArchiveService archive,
                     @Value("${investment.cotahist.close:18:00}") String close,
                     @Value("${investment.cotahist.publication:22:00}") String publication) {
        this.clock = clock.withZone(B3TradingCalendar.ZONE);
        calendar = archive.calendar();
        this.close = LocalTime.parse(close);
        this.publication = LocalTime.parse(publication);
        if (this.publication.isBefore(this.close)) throw new IllegalArgumentException("Janela de publicação inválida");
    }

    record Summary(LocalDate first, LocalDate last, int sessions, LocalDate expected, String status,
                   List<LocalDate> gaps) {}
    record Change(String symbol, LocalDate date, String kind, BigDecimal before, BigDecimal after) {}
    record Comparison(Summary previous, Summary proposed, int addedDays, List<LocalDate> lostDays,
                      int added, int preserved, int corrected, int missing, int conflicts,
                      List<String> identified, List<String> absent, String verdict, List<Change> changes) {}

    Summary summary(int year, SortedSet<LocalDate> days) {
        var now = LocalDateTime.now(clock);
        var today = now.toLocalDate();
        var through = year < today.getYear() ? LocalDate.of(year, 12, 31)
                : now.toLocalTime().isBefore(publication) && !days.contains(today) ? today.minusDays(1) : today;
        var due = calendar.previousOrSame(through);
        var expected = due.getYear() == year ? due : null;
        if (days.isEmpty()) return new Summary(null, null, 0, expected, "Indisponível", List.of());
        var gaps = LocalDate.of(year, 1, 1).datesUntil(days.last()).filter(calendar::session)
                .filter(d -> !days.contains(d)).toList();
        var pending = year == today.getYear() && calendar.session(today) && !days.contains(today)
                && !now.toLocalTime().isBefore(close) && now.toLocalTime().isBefore(publication);
        String status = !gaps.isEmpty() ? "Histórico incompleto"
                : expected != null && expected.isAfter(days.last()) ? "Desatualizado"
                : pending ? "Aguardando publicação" : "Atualizado";
        return new Summary(days.first(), days.last(), days.size(), expected, status, gaps);
    }

    Comparison compare(int year, CotahistValidator.Data old, CotahistValidator.Data next, boolean restore) {
        var changes = new ArrayList<Change>();
        int added = 0, corrected = 0, preserved = 0, missing = 0;
        var identified = new ArrayList<String>();
        var absent = new ArrayList<String>();
        var symbols = new TreeSet<>(old.prices().keySet());
        symbols.addAll(next.prices().keySet());
        for (var symbol : symbols) {
            var before = old.prices().getOrDefault(symbol, new TreeMap<>());
            var after = next.prices().getOrDefault(symbol, new TreeMap<>());
            (after.isEmpty() ? absent : identified).add(symbol);
            var dates = new TreeSet<>(before.keySet());
            dates.addAll(after.keySet());
            for (var date : dates) {
                var a = before.get(date);
                var b = after.get(date);
                String kind;
                if (a == null) { added++; kind = "Nova"; }
                else if (b == null) { missing++; kind = "Ausente"; }
                else if (a.compareTo(b) != 0) { corrected++; kind = "Corrigida"; }
                else { preserved++; continue; }
                changes.add(new Change(symbol, date, kind, a, b));
            }
        }
        next.conflicts().forEach(c -> changes.add(new Change(c.symbol(), c.date(), "Conflito", c.first(), c.second())));
        var lost = old.days().stream().filter(d -> !next.days().contains(d)).toList();
        var proposed = summary(year, next.days());
        var regression = missing > 0 || !lost.isEmpty();
        String verdict = !next.conflicts().isEmpty() || regression && !restore ? "Importação bloqueada"
                : regression || corrected > 0 || !absent.isEmpty() || !proposed.status.equals("Atualizado")
                ? "Apto com ressalvas" : "Apto para importação";
        return new Comparison(summary(year, old.days()), proposed, next.days().size() - old.days().size() + lost.size(),
                lost, added, preserved, corrected, missing, next.conflicts().size(), identified, absent, verdict, changes);
    }
}
