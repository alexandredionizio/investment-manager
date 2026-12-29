package com.investmanager.api.quote.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.zip.*;

/** Strict intake, isolated from the live calendar. */
@Component
class CotahistValidator {
    private final long expanded;
    private final int records, entries;
    private final Clock clock;

    CotahistValidator(@Value("${investment.cotahist.expanded:2000000000}") long expanded,
                      @Value("${investment.cotahist.records:8000000}") int records,
                      @Value("${investment.cotahist.entries:1}") int entries, Clock clock) {
        this.expanded = expanded;
        this.records = records;
        this.entries = entries;
        this.clock = clock;
    }

    static String digest(Path path) throws IOException {
        try (var in = Files.newInputStream(path)) {
            return transfer(in, OutputStream.nullOutputStream(), Long.MAX_VALUE);
        }
    }

    static String transfer(InputStream in, OutputStream out, long limit) throws IOException {
        MessageDigest hash;
        try { hash = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        byte[] buffer = new byte[65536];
        int count;
        while ((count = in.read(buffer)) != -1) {
            if ((limit -= count) < 0) throw new IllegalArgumentException("ZIP acima do limite de envio.");
            hash.update(buffer, 0, count);
            out.write(buffer, 0, count);
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    record Conflict(String symbol, LocalDate date, BigDecimal first, BigDecimal second) {}
    record Data(Map<String, TreeMap<LocalDate, BigDecimal>> prices, SortedSet<LocalDate> days,
                List<Conflict> conflicts) {}

    Data validate(Path path, int year, Set<String> symbols) throws IOException {
        // Bound the central directory before ZipFile allocates its index. One annual TXT, no ZIP64.
        try (var f = new RandomAccessFile(path.toFile(), "r")) {
            require(f.length() > 0, "O arquivo selecionado está vazio.");
            require(f.length() >= 4 && f.readInt() == 0x504b0304,
                    "O arquivo selecionado não é um ZIP válido ou está corrompido. Baixe novamente o arquivo original no site da B3.");
            require(f.length() >= 22, "ZIP corrompido ou incompleto.");
            f.seek(f.length() - 22);
            require(f.readInt() == 0x504b0506, "ZIP corrompido ou incompleto.");
            require(f.readInt() == 0 && f.readInt() == 0x01000100 && entries >= 1,
                    "O ZIP anual deve conter apenas um arquivo TXT.");
            long size = Integer.toUnsignedLong(Integer.reverseBytes(f.readInt()));
            long offset = Integer.toUnsignedLong(Integer.reverseBytes(f.readInt()));
            require(size <= 131072 && offset + size == f.length() - 22 && f.readShort() == 0,
                    "ZIP corrompido. Baixe outra cópia.");
        }
        var data = new Data(new TreeMap<>(), new TreeSet<>(), new ArrayList<>());
        symbols.forEach(s -> data.prices.put(s, new TreeMap<>()));
        try (var zip = new ZipFile(path.toFile());
             var stream = new ZipInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
            var entry = zip.entries().nextElement();
            var local = stream.getNextEntry();
            require(zip.size() == 1 && local != null && local.getName().equals(entry.getName()),
                    "Conteúdo interno incompatível. Use o ZIP original da B3.");
            String name = entry.getName().toUpperCase(Locale.ROOT);
            require(name.matches("COTAHIST_A[0-9]{4}[.]TXT"), "Nome interno inválido. Use o TXT anual original da B3.");
            checkYear(Integer.parseInt(name, 10, 14, 10), year);
            require(entry.getSize() > 0, "O TXT dentro do ZIP está vazio.");
            require(entry.getSize() <= expanded, "O TXT excede o limite após descompactação.");
            var parser = new Parser(year, data, LocalDate.now(clock.withZone(B3TradingCalendar.ZONE)));
            byte[] block = new byte[65536], line = new byte[980];
            int length = 0, n;
            long total = 0;
            while ((n = stream.read(block)) != -1) {
                require((total += n) <= expanded, "Expansão acima do limite.");
                for (int i = 0; i < n; i++) {
                    if (block[i] == '\n') {
                        parser.accept(line, length > 0 && line[length - 1] == '\r' ? length - 1 : length);
                        length = 0;
                    } else {
                        require(length < line.length && (block[i] >= 32 || block[i] < 0 || block[i] == '\r'),
                                "Linha inválida.");
                        line[length++] = block[i];
                    }
                }
            }
            if (length > 0) parser.accept(line, length);
            require(local.getCrc() == entry.getCrc(), "CRC inválido. Baixe novamente o arquivo da B3.");
            require(entry.getSize() == total
                    && local.getCompressedSize() == entry.getCompressedSize() && stream.getNextEntry() == null,
                    "Conteúdo interno incompatível.");
            require(parser.trailer, "Trailer ausente ou inválido.");
            require(!data.days.isEmpty(), "Nenhum registro válido de mercado à vista.");
        }
        return data;
    }

    static void checkYear(int actual, int expected) {
        require(actual == expected, "O arquivo selecionado pertence ao ano de " + actual
                + ", enquanto o ano de referência informado é " + expected + ". Confira o arquivo ou altere o ano de referência.");
    }

    private class Parser {
        final int year;
        final Data data;
        final LocalDate today;
        int count;
        String header;
        boolean trailer;
        LocalDate generated;
        final Map<String, LocalDate> dates = new HashMap<>();

        Parser(int year, Data data, LocalDate today) {
            this.year = year;
            this.data = data;
            this.today = today;
        }

        private boolean validCount(long declared) {
            // Observed annual files from 2020–24 count the two control lines as well.
            // Current files count only detail lines. Neither convention permits a tolerance.
            return declared == count || year >= 2020 && year <= 2024 && declared == count + 2L;
        }

        void accept(byte[] bytes, int length) {
            String line = new String(bytes, 0, length,
                    length == 245 ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8);
            require(!trailer && line.length() == 245 && line.indexOf('\ufffd') < 0 && line.indexOf('\r') < 0,
                    "Registro fora do layout de 245 caracteres.");
            if (header == null) {
                require(line.startsWith("00COTAHIST.") && digits(line, 11, 15) && line.startsWith("BOVESPA ",15)
                        && digits(line,23,31) && line.substring(31).isBlank(), "Cabeçalho inválido.");
                checkYear(Integer.parseInt(line, 11, 15, 10), year);
                header = line.substring(2, 31);
                generated = LocalDate.parse(line.substring(23, 31), DateTimeFormatter.BASIC_ISO_DATE);
                require(!generated.isBefore(LocalDate.of(year, 1, 1)) && !generated.isAfter(today),
                        "Data de geração inválida.");
                return;
            }
            if (line.startsWith("99")) {
                require(line.startsWith(header, 2) && digits(line, 31, 42)
                        && validCount(Long.parseLong(line, 31, 42, 10)) && line.substring(42).isBlank(),
                        "Trailer ou contagem inválida.");
                trailer = true;
                return;
            }
            require(++count <= records, "O TXT excede o limite de registros.");
            require(line.startsWith("01") && digits(line, 2, 10)
                    && digits(line, 24, 27) && digits(line, 56, 201) && digits(line, 202, 230)
                    && digits(line, 242, 245), "Registro incompatível com o layout anual.");
            var date = dates.computeIfAbsent(line.substring(2, 10), s -> LocalDate.parse(s, DateTimeFormatter.BASIC_ISO_DATE));
            require(date.getYear() == year && !date.isAfter(generated) && date.getDayOfWeek().getValue() <= 5,
                    "Data de negociação inválida.");
            require(Integer.parseInt(line, 210, 217, 10) > 0, "Fator de cotação inválido.");
            String symbol = line.substring(12, 24).strip();
            require(!symbol.isEmpty(), "Código de negociação ausente.");
            if (!line.startsWith("010", 24)) return;
            var series = data.prices.get(symbol);
            if (Long.parseLong(line, 108, 121, 10) == 0) {
                // An unrelated zero in the 2021 archive is neither a price nor session evidence.
                require(series == null, "Fechamento à vista inválido.");
                return;
            }
            data.days.add(date);
            if (series == null) return;
            var price = CotahistArchiveService.closingPrice(line);
            var old = series.putIfAbsent(date, price);
            if (old != null && old.compareTo(price) != 0) {
                require(data.conflicts.size() < 1000, "Excesso de conflitos no arquivo.");
                data.conflicts.add(new Conflict(symbol, date, old, price));
            }
        }
    }

    private static boolean digits(String line, int start, int end) {
        for (int i = start; i < end; i++) if (line.charAt(i) < '0' || line.charAt(i) > '9') return false;
        return true;
    }

    private static void require(boolean valid, String reason) {
        if (!valid) throw new IllegalArgumentException(reason);
    }
}
