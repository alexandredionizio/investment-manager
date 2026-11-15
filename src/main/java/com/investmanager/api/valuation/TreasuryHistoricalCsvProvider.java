package com.investmanager.api.valuation;

import com.investmanager.api.quote.model.HistoricalQuote;
import com.investmanager.api.shared.integration.ExternalCalls;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.*;

/** Official Tesouro Transparente PU Base Manha, scoped to actual title and maturity.
 * No interpolation, current-price backfill, or estimated market quotes. */
@Component
public class TreasuryHistoricalCsvProvider {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd/MM/uuuu")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final Map<ValuationTerms.Instrument, String> NAMES = Map.of(
            ValuationTerms.Instrument.TESOURO_SELIC, "Tesouro Selic",
            ValuationTerms.Instrument.TESOURO_PREFIXADO, "Tesouro Prefixado",
            ValuationTerms.Instrument.TESOURO_PREFIXADO_JUROS, "Tesouro Prefixado com Juros Semestrais",
            ValuationTerms.Instrument.TESOURO_IPCA, "Tesouro IPCA+",
            ValuationTerms.Instrument.TESOURO_IPCA_JUROS, "Tesouro IPCA+ com Juros Semestrais",
            ValuationTerms.Instrument.TESOURO_RENDA, "Tesouro RendA+ Aposentadoria Extra");
    private final RestClient client;
    private final ExternalCalls calls;
    private final String url;
    private volatile String snapshot;
    private volatile Instant cachedAt = Instant.EPOCH;

    public TreasuryHistoricalCsvProvider(@Qualifier("treasuryRestClient") RestClient client,
            ExternalCalls calls,
            @Value("${treasury.csv-url:https://www.tesourotransparente.gov.br/ckan/dataset/df56aa42-484a-4a59-8184-7676580c81e3/resource/796d2059-14e9-44e3-80c9-2d9e30b405c1/download/precotaxatesourodireto.csv}") String url) {
        this.client = client;
        this.calls = calls;
        this.url = url;
    }

    public List<HistoricalQuote> quotes(ValuationTerms.Instrument instrument, LocalDate maturity,
            LocalDate from, LocalDate to) {
        if (instrument == null || !NAMES.containsKey(instrument) || maturity == null ||
                from == null || to == null || to.isBefore(from))
            throw new ValuationUnavailableException("Identificação ou período do título inválido");
        return parseHistory(csv(), NAMES.get(instrument), maturity, from, to);
    }

    private synchronized String csv() {
        if (snapshot != null && Instant.now().isBefore(cachedAt.plus(Duration.ofMinutes(15)))) return snapshot;
        try {
            String content = calls.get("treasury", "official-history", () -> {
                byte[] bytes = client.get().uri(url).retrieve().body(byte[].class);
                if (bytes == null || bytes.length == 0)
                    throw new ValuationUnavailableException("Arquivo histórico do Tesouro vazio");
                String value = decodeOfficialCsv(bytes);
                // Validate before caching; never keep an HTML error response as market data.
                validateOfficialHeader(value);
                return value;
            });
            snapshot = content;
            cachedAt = Instant.now();
            return content;
        } catch (com.investmanager.api.shared.integration.ExternalIntegrationException failure) {
            // A previously validated CSV is still authoritative for past dates.
            // Reuse briefly on transient network/server failure; never fabricate prices.
            if (snapshot != null && Instant.now().isBefore(cachedAt.plus(Duration.ofHours(24))))
                return snapshot;
            throw failure;
        }
    }

    static String decodeOfficialCsv(byte[] bytes) {
        String utf8 = new String(bytes, StandardCharsets.UTF_8);
        return utf8.indexOf('\uFFFD') >= 0 ? new String(bytes, StandardCharsets.ISO_8859_1) : utf8;
    }

    static void validateOfficialHeader(String csv) {
        if (csv == null || csv.isBlank())
            throw new ValuationUnavailableException("Arquivo histórico do Tesouro vazio");
        String firstLine = csv.replace("\uFEFF", "").stripLeading().split("\r?\n", 2)[0];
        // Match actual official CSV headers, not an arbitrary successful HTTP response.
        String[] columns = firstLine.split(";", -1);
        column(columns, "Tipo Titulo");
        column(columns, "Data Vencimento");
        column(columns, "Data Base");
        column(columns, "PU Base Manha");
    }

    static List<HistoricalQuote> parseHistory(String csv, String expectedTitle, LocalDate maturity,
            LocalDate from, LocalDate to) {
        String[] lines = csv.replace("\r", "").replace("\uFEFF", "").split("\n");
        if (lines.length == 0) throw new ValuationUnavailableException("Histórico do Tesouro vazio");
        String[] header = lines[0].split(";", -1);
        int titleCol = column(header, "Tipo Titulo"), maturityCol = column(header, "Data Vencimento");
        int dateCol = column(header, "Data Base"), priceCol = column(header, "PU Base Manha");
        Map<LocalDate, BigDecimal> values = new TreeMap<>();
        LocalDate earliest = from.minusDays(7);
        for (int i = 1; i < lines.length; i++) {
            if (lines[i].isBlank()) continue;
            String[] fields = lines[i].split(";", -1);
            if (fields.length != header.length)
                throw new ValuationUnavailableException("Linha inválida no histórico oficial do Tesouro");
            if (!clean(fields[titleCol]).equalsIgnoreCase(expectedTitle)) continue;
            if (!LocalDate.parse(clean(fields[maturityCol]), DATE).equals(maturity)) continue;
            LocalDate day = LocalDate.parse(clean(fields[dateCol]), DATE);
            if (day.isBefore(earliest) || day.isAfter(to)) continue;
            String raw = clean(fields[priceCol]);
            if (raw.isBlank()) continue;
            BigDecimal value = new BigDecimal(raw.replace(".", "").replace(",", "."));
            if (value.signum() <= 0) throw new ValuationUnavailableException("PU oficial inválido");
            BigDecimal duplicate = values.putIfAbsent(day, value);
            if (duplicate != null && duplicate.compareTo(value) != 0)
                throw new ValuationUnavailableException("PUs históricos oficiais conflitantes");
        }
        if (!values.isEmpty() && values.keySet().stream().max(LocalDate::compareTo).orElseThrow()
                .isBefore(to.minusDays(7)))
            throw new ValuationUnavailableException("Não há preço oficial recente no fim do período solicitado");
        return values.entrySet().stream().map(e -> new HistoricalQuote(e.getKey(), e.getValue())).toList();
    }

    private static String clean(String value) { return value.replace("\"", "").strip(); }
    private static String normalizeHeader(String value) {
        return java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "").toLowerCase(java.util.Locale.ROOT);
    }
    private static int column(String[] header, String name) {
        for (int i = 0; i < header.length; i++) if (normalizeHeader(clean(header[i])).equals(normalizeHeader(name))) return i;
        throw new ValuationUnavailableException("Coluna ausente no histórico do Tesouro: " + name);
    }
}
