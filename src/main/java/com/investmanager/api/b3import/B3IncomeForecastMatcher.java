package com.investmanager.api.b3import;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;

/** Read-only classification. Recomputed under a transaction lock before any settlement. */
@Service
public class B3IncomeForecastMatcher {
    private final JdbcTemplate jdbc;

    public B3IncomeForecastMatcher(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Match(String status, Long expectedId, BigDecimal expectedAmount) {
        public static Match none() { return new Match("NONE", null, null); }
    }
    record Candidate(Long id, BigDecimal amount, String institution) {}
    record Key(long asset, String type, LocalDate date, BigDecimal quantity) {
        Key { quantity = quantity.stripTrailingZeros(); }
    }

    java.util.Map<Key,List<Candidate>> pending(long portfolio) {
        var result = new java.util.HashMap<Key,List<Candidate>>();
        jdbc.query("""
                SELECT asset_id,income_type,expected_payment_date,quantity,id,expected_net_amount,institution
                FROM b3_expected_incomes WHERE portfolio_id=? AND matched_income_id IS NULL
                """, rs -> {
            var key = new Key(rs.getLong(1), rs.getString(2), rs.getDate(3).toLocalDate(), rs.getBigDecimal(4));
            result.computeIfAbsent(key, ignored -> new java.util.ArrayList<>())
                    .add(new Candidate(rs.getLong(5),rs.getBigDecimal(6),rs.getString(7)));
        }, portfolio);
        return result;
    }

    static Match match(List<Candidate> candidates, BigDecimal credited, String institution) {
        if (candidates.isEmpty()) return Match.none();
        // The B3 institution must agree. A missing institution cannot establish identity.
        String source = normalize(institution);
        if (source.isEmpty()) return new Match("AMBIGUOUS", null, null);
        List<Candidate> matchingInstitution = candidates.stream()
                .filter(candidate -> source.equals(normalize(candidate.institution()))).toList();
        if (matchingInstitution.size() != 1) return new Match("AMBIGUOUS", null, null);
        Candidate candidate = matchingInstitution.getFirst();
        if (candidate.amount().subtract(credited).abs().compareTo(new BigDecimal("0.01")) <= 0)
            return new Match("EXACT", candidate.id(), candidate.amount());
        return new Match("DIFFERENT_AMOUNT", candidate.id(), candidate.amount());
    }

    private static String normalize(String value) {
        if (value == null) return "";
        return Normalizer.normalize(value, Normalizer.Form.NFD).replaceAll("\\p{M}+", "")
                .trim().toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
    }
}
