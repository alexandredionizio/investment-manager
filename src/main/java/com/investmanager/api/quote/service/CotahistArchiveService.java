package com.investmanager.api.quote.service;

import com.investmanager.api.quote.model.HistoricalQuote;
import com.investmanager.api.valuation.ValuationUnavailableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Collection;
import java.util.HashMap;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Reads locally provided B3 yearly COTAHIST archives; no downloads, no synthetic quotations. */
@Service
public class CotahistArchiveService {
    private static final Logger log = LoggerFactory.getLogger(CotahistArchiveService.class);
    private static final DateTimeFormatter B3_DATE = DateTimeFormatter.BASIC_ISO_DATE;
    // Official annual archives can exceed 800 MB uncompressed. Still bound decompression.
    private static final long MAX_UNCOMPRESSED_BYTES = 1_500_000_000L;
    private static final long MAX_RECORDS = 6_500_000L;
    private final Path directory;
    private final CotahistQuoteStore store;
    // Cache only requested ticker/year, never the entire multi-million-row archive.
    private final Map<SymbolYear, CachedQuotes> cached = new ConcurrentHashMap<>();

    public CotahistArchiveService(String directory) { this(directory, null); }

    private final B3TradingCalendar calendar;
    private record Version(long stamp, long size) {}
    private final Map<Integer, Version> versions = new HashMap<>();
    private final Set<Integer> indexed = new java.util.HashSet<>();
    private final Map<Integer, java.util.Optional<CotahistQuoteStore.Snapshot>> selected = new HashMap<>();

    Path managedDirectory() { return directory.resolve("versions"); }

    synchronized void refresh(int year, Collection<LocalDate> days) {
        selected.remove(year);
        cached.keySet().removeIf(k -> k.year() == year);
        versions.remove(year);
        indexed.remove(year);
        calendar.replace(year, days);
    }

    private CotahistQuoteStore.Snapshot selection(int year) {
        return store == null ? null : selected.computeIfAbsent(year, store::active).orElse(null);
    }

    public B3TradingCalendar calendar() { return calendar; }

    @org.springframework.beans.factory.annotation.Autowired
    public CotahistArchiveService(@Value("${investment.market-data.cotahist-directory:data/cotahist}") String directory,
                                  CotahistQuoteStore store, java.time.Clock clock,
                                  @Value("${investment.market.b3-events:}") String events) {
        this(directory, store, new B3TradingCalendar(clock, events));
    }

    public CotahistArchiveService(String directory, CotahistQuoteStore store) {
        this(directory, store, new B3TradingCalendar());
    }

    private CotahistArchiveService(String directory, CotahistQuoteStore store, B3TradingCalendar calendar) {
        this.calendar = calendar;
        this.store = store;
        this.directory = Path.of(directory == null || directory.isBlank() ? "data/cotahist" : directory)
                .toAbsolutePath().normalize();
    }

    public boolean coversRequiredYears(LocalDate from, LocalDate to) {
        if (from == null || to == null || from.isAfter(to)) return false;
        for (int year = from.getYear(); year <= to.getYear(); year++) {
            if (!validArchive(year) && (store == null || !store.hasYear(year))) return false;
        }
        return true;
    }

    /** One decompression per year for the requested portfolio, shared by concurrent dashboard requests. */
    public synchronized void prepare(Collection<String> tickers, LocalDate from, LocalDate to) {
        if (from == null || to == null || from.isAfter(to)) return;
        Set<String> symbols = tickers.stream().filter(t -> t != null && !t.isBlank())
                .map(t -> t.trim().toUpperCase(Locale.ROOT)).collect(Collectors.toSet());
        if (symbols.isEmpty()) return;
        for (int year = from.getYear(); year <= to.getYear(); year++) {
            try {
                var pinned = selection(year);
                Path path = pinned != null && pinned.hash() != null
                        ? managedDirectory().resolve(pinned.hash() + ".zip") : archivePath(year);
                if (path != null && !Files.isRegularFile(path)) path = null;
                Long stamp = path == null ? null : Files.getLastModifiedTime(path).toMillis();
                Long size = path == null ? null : Files.size(path);
                if (pinned != null) {
                    if (!Long.valueOf(pinned.size()).equals(size)
                            || pinned.hash() == null && !Long.valueOf(pinned.stamp()).equals(stamp)) path = null;
                    stamp = pinned.stamp();
                    size = pinned.size();
                    if (!indexed.contains(year)) {
                        calendar.replace(year, store.observed(year, pinned));
                        indexed.add(year);
                        versions.put(year, new Version(stamp, size));
                    }
                }
                if (stamp != null) {
                    var version = new Version(stamp, size);
                    if (!version.equals(versions.put(year, version))) {
                        calendar.forget(year);
                        indexed.remove(year);
                    }
                } else if (store == null) {
                    calendar.forget(year);
                    indexed.remove(year);
                }
                int archiveYear = year;
                Long currentStamp = stamp, currentSize = size;
                Set<String> missing = symbols.stream().filter(symbol -> {
                    CachedQuotes found = cached.get(new SymbolYear(symbol, archiveYear));
                    return found == null || (currentStamp == null && store == null)
                            || (currentStamp != null && (found.stamp() != currentStamp || found.size() != currentSize));
                }).collect(Collectors.toSet());
                if (missing.isEmpty()) continue;
                if (path == null && store == null) {
                    missing.forEach(symbol -> cached.remove(new SymbolYear(symbol, archiveYear)));
                    continue;
                }
                if (store != null) {
                    var imports = store.find(missing, year, stamp, size);
                    if (!imports.isEmpty() && !indexed.contains(year)) {
                        calendar.observe(year, store.sessions(year, stamp, size));
                        indexed.add(year);
                    }
                    imports.forEach((symbol, saved) -> {
                        cached.put(new SymbolYear(symbol, archiveYear),
                                new CachedQuotes(saved.stamp(), saved.size(), saved.prices()));
                        calendar.observe(archiveYear, saved.prices().keySet());
                        missing.remove(symbol);
                    });
                }
                if (missing.isEmpty() || path == null) continue;
                if (pinned != null && pinned.hash() != null && !pinned.hash().equals(CotahistValidator.digest(path)))
                    throw new IllegalArgumentException("Arquivo ativo alterado");
                var parsed = parse(path, year, missing);
                indexed.add(year);
                if (store != null) {
                    store.save(year, stamp, size, parsed);
                    if (pinned == null) selected.remove(year);
                }
                parsed.forEach((symbol, prices) -> cached.put(new SymbolYear(symbol, archiveYear),
                        new CachedQuotes(currentStamp, currentSize, prices)));
            } catch (Exception invalid) {
                for (String symbol : symbols) cached.remove(new SymbolYear(symbol, year));
                log.warn("cotahistReadFailure year={} reason={}", year, invalid.getClass().getSimpleName());
                throw new ValuationUnavailableException("Falha ao processar COTAHIST " + year
                        + " para " + String.join(", ", new java.util.TreeSet<>(symbols))
                        + "; consulte cotahistReadFailure no log do backend");
            }
        }
    }

    public synchronized List<HistoricalQuote> quotes(String ticker, LocalDate from, LocalDate to) {
        if (from == null || to == null || from.isAfter(to) || ticker == null || ticker.isBlank()) return List.of();
        String symbol = ticker.trim().toUpperCase(Locale.ROOT);
        prepare(List.of(symbol), from, to);
        var merged = new java.util.ArrayList<HistoricalQuote>();
        for (int year = from.getYear(); year <= to.getYear(); year++) {
            var found = cached.get(new SymbolYear(symbol, year));
            if (found == null) return List.of();
            found.prices().subMap(from, true, to, true).forEach((date, price) -> merged.add(new HistoricalQuote(date, price)));
        }
        return List.copyOf(merged);
    }

    /** Last official observation across the year boundary, even before the new archive arrives. */
    public synchronized Map<String, HistoricalQuote> latest(Collection<String> tickers, LocalDate from, LocalDate to) {
        var remaining = new java.util.HashSet<>(tickers);
        var result = new HashMap<String, HistoricalQuote>();
        // Fast path for the current archive. Only discover older years for unresolved symbols.
        var years = new java.util.TreeSet<Integer>(java.util.Comparator.reverseOrder());
        years.add(to.getYear());
        while (!years.isEmpty() && !remaining.isEmpty()) {
            int year = years.pollFirst();
            if (year < from.getYear() || year > to.getYear()) continue;
            try {
                prepare(remaining, LocalDate.of(year, 1, 1), LocalDate.of(year, 12, 31));
                for (String symbol : remaining) {
                    var stored = cached.get(new SymbolYear(symbol, year));
                    if (stored == null) continue;
                    var last = stored.prices().floorEntry(to);
                    if (last != null && !last.getKey().isBefore(from))
                        result.put(symbol, new HistoricalQuote(last.getKey(), last.getValue()));
                }
                remaining.removeAll(result.keySet());
            } catch (ValuationUnavailableException invalid) {
                // The archive failure was logged. Older confirmed prices remain eligible.
            }
            if (year == to.getYear() && !remaining.isEmpty() && year > from.getYear()) {
                if (store != null) years.addAll(store.yearsBefore(year));
                if (Files.isDirectory(directory)) {
                    try (var files = Files.list(directory)) {
                        files.map(p -> p.getFileName().toString())
                                .filter(n -> n.matches("COTAHIST_A[0-9]{4}[.](ZIP|zip)"))
                                .map(n -> Integer.parseInt(n.substring(10, 14)))
                                .filter(y -> y < year).forEach(years::add);
                    } catch (java.io.IOException failure) {
                        log.warn("cotahistDirectoryUnavailable");
                    }
                }
            }
        }
        return Map.copyOf(result);
    }

    Path archivePath(int year) {
        Path upper = directory.resolve("COTAHIST_A" + year + ".ZIP");
        if (Files.isRegularFile(upper)) return upper;
        Path lower = directory.resolve("COTAHIST_A" + year + ".zip");
        return Files.isRegularFile(lower) ? lower : null;
    }

    private boolean validArchive(int year) {
        Path path = archivePath(year);
        if (path == null) return false;
        try (var zip = new ZipFile(path.toFile())) {
            return findEntry(zip, year) != null;
        } catch (Exception invalid) {
            return false;
        }
    }

    private ZipEntry findEntry(ZipFile zip, int year) {
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            var entry = entries.nextElement();
            String filename = entry.getName().replace('\\', '/');
            filename = filename.substring(filename.lastIndexOf('/') + 1);
            if (!entry.isDirectory() && filename.toUpperCase(Locale.ROOT)
                    .matches("COTAHIST[_\\.]A?" + year + "\\.TXT")) {
                if (entry.getSize() < 0 || entry.getSize() > MAX_UNCOMPRESSED_BYTES) return null;
                return entry;
            }
        }
        return null;
    }

    Map<String, TreeMap<LocalDate, BigDecimal>> parse(Path path, int year, Set<String> symbols) throws Exception {
        var result = new HashMap<String, TreeMap<LocalDate, BigDecimal>>();
        symbols.forEach(symbol -> result.put(symbol, new TreeMap<>()));
        var sessions = new java.util.HashSet<LocalDate>();
        String lastDay = null;
        try (var zip = new ZipFile(path.toFile())) {
            ZipEntry txt = findEntry(zip, year);
            if (txt == null) throw new IllegalArgumentException("COTAHIST ausente ou fora do limite");
            try (var reader = new BufferedReader(new InputStreamReader(zip.getInputStream(txt), StandardCharsets.ISO_8859_1))) {
                String line;
                boolean header = false, trailer = false;
                long count = 0, bytes = 0, malformedOtherSymbols = 0;
                while ((line = reader.readLine()) != null) {
                    bytes += line.length() + 1L;
                    if (line.length() > 245) {
                        String utf8 = new String(line.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
                        if (utf8.length() == 245 && utf8.indexOf('\ufffd') < 0) line = utf8;
                    }
                    if (++count > MAX_RECORDS || bytes > MAX_UNCOMPRESSED_BYTES)
                        throw new IllegalArgumentException("COTAHIST acima do limite seguro");
                    // A corrupted/unusual quotation for another instrument must not
                    // invalidate millions of valid quotations for the requested ticker.
                    // Keep strict validation for header/trailer and for the target ticker.
                    if (line.startsWith("00")) {
                        if (line.length() != 245) throw new IllegalArgumentException("Header fora do layout B3");
                        header = true;
                        continue;
                    }
                    if (line.startsWith("99")) {
                        if (line.length() != 245) throw new IllegalArgumentException("Trailer fora do layout B3");
                        trailer = true;
                        break;
                    }
                    if (!line.startsWith("01") || line.length() < 24) {
                        malformedOtherSymbols++;
                        continue;
                    }
                    // Capture the market, even if the requested ticker did not trade.
                    if (line.length() == 245 && line.startsWith("010", 24)
                            && (lastDay == null || !line.startsWith(lastDay, 2))) {
                        try {
                            String day = line.substring(2, 10);
                            var date = LocalDate.parse(day, B3_DATE);
                            if (date.getYear() == year && Long.parseLong(line, 108, 121, 10) > 0
                                    && Integer.parseInt(line, 210, 217, 10) > 0) {
                                sessions.add(date);
                                lastDay = day;
                            }
                        } catch (java.time.DateTimeException | NumberFormatException ignored) {
                            // Target ticker validation remains strict below.
                        }
                    }
                    String symbol = line.substring(12, 24).trim().toUpperCase(Locale.ROOT);
                    var prices = result.get(symbol);
                    if (prices == null) {
                        if (line.length() != 245) malformedOtherSymbols++;
                        continue;
                    }
                    if (line.length() != 245)
                        throw new IllegalArgumentException("Registro fora do layout B3 para " + symbol);
                    if (!"010".equals(line.substring(24, 27))) continue;
                    LocalDate date = LocalDate.parse(line.substring(2, 10), B3_DATE);
                    if (date.getYear() != year) throw new IllegalArgumentException("Ano incorreto");
                    BigDecimal price = closingPrice(line);
                    if (price.signum() <= 0) continue;
                    BigDecimal old = prices.putIfAbsent(date, price);
                    if (old != null && old.compareTo(price) != 0)
                        throw new IllegalArgumentException("Cotação conflitante");
                }
                if (!header || !trailer) throw new IllegalArgumentException("COTAHIST incompleto");
                if (malformedOtherSymbols > 0)
                    log.warn("cotahistIgnoredOtherSymbolRecords year={} count={}", year, malformedOtherSymbols);
            }
        }
        calendar.observe(year, sessions);
        return result;
    }

    static BigDecimal closingPrice(String line) {
        int factor = Integer.parseInt(line, 210, 217, 10);
        if (factor <= 0) throw new IllegalArgumentException("Fator de cotação inválido");
        return BigDecimal.valueOf(Long.parseLong(line, 108, 121, 10), 2).divide(BigDecimal.valueOf(factor));
    }

    private record SymbolYear(String symbol, int year) {}
    private record CachedQuotes(long stamp, long size, TreeMap<LocalDate, BigDecimal> prices) {}
}
