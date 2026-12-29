package com.investmanager.api.quote.service;

import com.investmanager.api.auth.security.JwtService;
import com.investmanager.api.user.entity.User;
import com.investmanager.api.user.repository.UserRepository;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;
import java.util.zip.*;
import static org.junit.jupiter.api.Assertions.*;

@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "brapi.token=test-token", "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="})
@Testcontainers
class CotahistAdminIntegrationTest {
    @Container @ServiceConnection static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
    @TempDir static Path directory;
    @DynamicPropertySource static void config(DynamicPropertyRegistry props) {
        props.add("investment.market-data.cotahist-directory", () -> directory.toString());
    }
    @Autowired JdbcTemplate db;
    @Autowired UserRepository users;
    @Autowired JwtService jwt;
    @Autowired CotahistQuoteStore store;
    @Autowired CotahistArchiveService archive;
    @LocalServerPort int port;
    final JsonMapper json = new JsonMapper();
    final HttpClient client = HttpClient.newHttpClient();
    String token;

    static byte[] zip(String entry, String... rows) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry(entry));
            for (var row : rows) zip.write(("%-245s\r\n".formatted(row)).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        }
        return bytes.toByteArray();
    }

    static String line(String date, long cents) {
        var line = new StringBuilder("01" + date + "02TEST3       010" + " ".repeat(29) + "0".repeat(189));
        line.replace(108,121,"%013d".formatted(cents));
        line.replace(210,217,"0000001");
        return line.toString();
    }

    static final String HEADER = "00COTAHIST.2025BOVESPA 20250131";
    static final String TRAILER = "99COTAHIST.2025BOVESPA 2025013100000000001";

    JsonNode request(String path, byte[] body, int expected) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/admin/cotahist" + path));
        if (token != null) req.header("Authorization","Bearer " + token);
        if (body != null) req.header("Content-Type", path.contains("?name=") ? "application/zip" : "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        var res = client.send(req.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, res.statusCode());
        return expected == 200 ? json.readTree(res.body()) : null;
    }

    JsonNode await(JsonNode job, String phase) throws Exception {
        for (int i=0; i<150 && !phase.equals(job.get("phase").asString()); i++) {
            if ("Falha".equals(job.get("phase").asString())) fail(job.get("error").asString());
            Thread.sleep(40);
            job = request("/jobs/" + job.get("id").asString(), null, 200);
        }
        assertEquals(phase,job.get("phase").asString());
        return job;
    }

    JsonNode confirm(JsonNode job) throws Exception {
        return request("/jobs/" + job.get("id").asString() + "/confirm", "{\"confirmed\":true}".getBytes(), 200);
    }

    @Test void permissionPreviewStaleContentActivationAndReversal() throws Exception {
        var user = users.save(new User("Teste","admin@example.invalid","unused"));
        request("", null, 401);
        token = jwt.generateToken(user);
        request("", null, 403);
        db.update("UPDATE users SET cotahist_admin=true WHERE id=?", user.getId());
        var date = LocalDate.of(2025,1,2);
        store.save(2025,100,500,Map.of("TEST3",new TreeMap<>(Map.of(date,new java.math.BigDecimal("10")))));
        assertEquals("10", archive.quotes("TEST3",date,date).getFirst().closePrice().toPlainString());
        var path = "/2025/preview?name=arquivo.zip";
        var bytes = zip("COTAHIST_A2025.TXT",HEADER,line("20250102",1500),TRAILER);
        var job = await(request(path,bytes,200),"Prévia disponível");
        assertEquals(1,job.get("preview").get("corrected").asInt());
        request(path,bytes,409);
        request("/jobs/" + job.get("id").asString() + "/confirm","{}".getBytes(),400);
        request("/jobs/" + job.get("id").asString() + "/confirm","{\"confirmed\":false}".getBytes(),409);
        assertEquals(100,store.active(2025).orElseThrow().stamp());
        try (var paths = Files.list(archive.managedDirectory())) {
            Files.writeString(paths.filter(p -> p.toString().endsWith(".part")).findFirst().orElseThrow(),"alterado");
        }
        await(confirm(job),"Falha");
        assertEquals(100,store.active(2025).orElseThrow().stamp());
        var updated = zip("COTAHIST_A2025.TXT",HEADER,line("20250102",1600),TRAILER);
        job = await(request(path,updated,200),"Prévia disponível");
        await(confirm(job),"Concluído");
        assertEquals(16,archive.quotes("TEST3",date,date).getFirst().closePrice().intValueExact());
        var identical = request("/2025/preview?name=outro.zip",updated,200);
        assertEquals("Informação", identical.get("phase").asString());
        assertEquals("IDENTICAL", identical.get("code").asString());
        assertEquals("INFO", request("", null, 200).get("history").get(0).get("severity").asString());
        assertEquals(2,request("",null,200).get("versions").valueStream()
                .filter(v -> v.get("year").asInt() == 2025).count());
        job = await(request("/2025/restore/100_500",new byte[0],200),"Prévia disponível");
        await(confirm(job),"Concluído");
        assertEquals(10,new CotahistArchiveService(directory.toString(),store)
                .quotes("TEST3",date,date).getFirst().closePrice().intValueExact());
        assertEquals(2,db.queryForObject("select count(*) from cotahist_versions where archive_year=2025",Integer.class));
    }

    @Test void measureSyntheticYearAndRestoreWithMissingPhysicalSource() throws Exception {
        var user = users.save(new User("Teste","performance@example.invalid","unused"));
        db.update("UPDATE users SET cotahist_admin=true WHERE id=?",user.getId());
        token = jwt.generateToken(user);
        var rows = new ArrayList<String>();
        rows.add("00COTAHIST.2024BOVESPA 20241231");
        var previous = new TreeMap<String,TreeMap<LocalDate,java.math.BigDecimal>>();
        var dates = LocalDate.of(2024,1,1).datesUntil(LocalDate.of(2025,1,1))
                .filter(archive.calendar()::session).limit(244).toList();
        for (int n = 0; n < 41; n++) {
            String symbol = "MOCK" + (n+10);
            var series = new TreeMap<LocalDate,java.math.BigDecimal>();
            previous.put(symbol,series);
            for (var day : dates) {
                if (series.size()<217) series.put(day,java.math.BigDecimal.TEN);
                rows.add(line(day.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE),1000)
                        .replace("TEST3 ",symbol));
            }
        }
        rows.add("99COTAHIST.2024BOVESPA 20241231" + "%011d".formatted(rows.size()-1));
        var bytes = zip("COTAHIST_A2024.TXT",rows.toArray(String[]::new));
        store.save(2024,110,520,previous);
        var heap = java.lang.management.ManagementFactory.getMemoryMXBean();
        var peak = new java.util.concurrent.atomic.AtomicLong();
        try (var sampler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()) {
            sampler.scheduleAtFixedRate(() -> peak.accumulateAndGet(heap.getHeapMemoryUsage().getUsed(),Math::max),
                    0,20,java.util.concurrent.TimeUnit.MILLISECONDS);
            long start = System.nanoTime();
            var job = request("/2024/preview?name=ano.zip",bytes,200);
            long uploaded = System.nanoTime();
            job = await(job,"Prévia disponível");
            long ready = System.nanoTime();
            assertEquals(41*27,job.get("preview").get("added").asInt());
            await(confirm(job),"Concluído");
            long activated = System.nanoTime();
            var current = store.active(2024).orElseThrow();
            var file = archive.managedDirectory().resolve(current.hash()+".zip");
            Files.move(file,file.resolveSibling("missing.tmp"));
            var cold = new CotahistArchiveService(directory.toString(),store);
            assertEquals(244,cold.quotes("MOCK10",dates.getFirst(),dates.getLast()).size());
            assertTrue(cold.quotes("UNKNOWN",dates.getFirst(),dates.getLast()).isEmpty());
            job = await(request("/2024/restore/110_520",new byte[0],200),"Prévia disponível");
            assertEquals(41*27,job.get("preview").get("missing").asInt());
            long restoring = System.nanoTime();
            await(confirm(job),"Concluído");
            long done = System.nanoTime();
            System.out.printf("IM070 syntheticBytes=%d uploadMs=%d previewMs=%d activateMs=%d restoreMs=%d%n",
                    bytes.length,(uploaded-start)/1000000,(ready-uploaded)/1000000,(activated-ready)/1000000,(done-restoring)/1000000);
            assertEquals(217,archive.quotes("MOCK10", dates.getFirst(),dates.getLast()).size());
            System.out.printf("IM070 sampledJvmHeapMiB=%d%n",peak.get()/1048576);
        }
    }

    @Test void verifyLegacyRequiresAllPricesEvenWithSameSizeAndDates() throws Exception {
        var user = users.save(new User("Verificar","legacy@example.invalid","unused"));
        db.update("UPDATE users SET cotahist_admin=true WHERE id=?",user.getId());
        token = jwt.generateToken(user);
        var bytes = zip("COTAHIST_A2023.TXT",HEADER.replace("2025","2023"),
                line("20230102",1234),TRAILER.replace("2025","2023"));
        var day = LocalDate.of(2023,1,2);
        store.save(2023,123,bytes.length,Map.of("TEST3",new TreeMap<>(Map.of(day,java.math.BigDecimal.TEN))));
        var path = "/2023/verify/123_" + bytes.length + "?name=copia.zip";
        assertEquals("COPY_MISMATCH", await(request(path,bytes,200),"Divergência").get("code").asString());
        assertNull(db.queryForObject("select integrity from cotahist_versions where archive_year=2023",String.class));
        assertNull(store.active(2023).orElseThrow().hash());
        db.update("update cotahist_quotes set close_price=12.34 where import_id in (select id from cotahist_imports where archive_year=2023)");
        await(request(path,bytes,200),"Concluído");
        var verified = store.active(2023).orElseThrow();
        assertNotNull(verified.hash());
        await(request(path,bytes,200),"Concluído");
        assertEquals(verified,store.active(2023).orElseThrow());
        assertEquals(1,db.queryForObject("select count(*) from cotahist_versions where archive_year=2023",Integer.class));
    }

    @Test void externalCheckIsScopedToOneLegacyVersionAndCannotInvalidateStoredFiles() throws Exception {
        var user = users.save(new User("Teste","copies@example.invalid","unused"));
        db.update("UPDATE users SET cotahist_admin=true WHERE id=?",user.getId());
        token = jwt.generateToken(user);
        var header = HEADER.replace("2025","2022");
        var trailer = TRAILER.replace("2025","2022");
        var older = zip("COTAHIST_A2022.TXT",header,line("20220103",1000),trailer);
        var latest = zip("COTAHIST_A2022.TXT",header,line("20220103",1000),line("20220104",1200),
                trailer.substring(0,trailer.length()-1) + "2");
        var path = Files.write(directory.resolve("COTAHIST_A2022.ZIP"),latest);
        var stamp = Files.getLastModifiedTime(path).toMillis();
        var day = LocalDate.of(2022,1,3);
        store.save(2022,stamp,latest.length,Map.of("TEST3",new TreeMap<>(Map.of(
                day,java.math.BigDecimal.TEN,day.plusDays(1),java.math.BigDecimal.valueOf(12)))));
        db.update("insert into cotahist_versions(archive_year,archive_stamp,archive_size,filename) values (2022,123,?,'COTAHIST_A2022.ZIP')",older.length);
        store.save(2022,123,older.length,Map.of("TEST3",new TreeMap<>(Map.of(day,java.math.BigDecimal.TEN))));
        var active = stamp + "_" + latest.length;
        var previous = "123_" + older.length;
        var current = "/2022/verify/" + active;
        var prior = "/2022/verify/" + previous;
        var renamed = "?name=COTAHIST_A2022_2022-01-03.ZIP";
        var empty = new byte[0];
        var quotes = "select q.* from cotahist_quotes q join cotahist_imports i on i.id=q.import_id where i.archive_year=2022 order by 1,2";
        var before = db.queryForList(quotes);
        assertEquals("UNAVAILABLE", await(request(prior,empty,200),"Rejeitado").get("code").asString());
        assertEquals(active,await(request(current,empty,200),"Concluído").get("verificationKey").asString());
        var selected = store.active(2022).orElseThrow();
        assertEquals(CotahistValidator.digest(path),selected.hash());
        assertEquals(previous,await(request(prior+renamed,older,200),"Concluído").get("verificationKey").asString());
        var versions = "select * from cotahist_versions where archive_year=2022 order by archive_stamp";
        var confirmed = db.queryForList(versions);
        assertEquals(2,confirmed.size());
        assertTrue(confirmed.stream().allMatch(v -> "VERIFIED".equals(v.get("integrity"))));
        var rejected = await(request(current+renamed,older,200),"Divergência");
        assertEquals("COPY_MISMATCH",rejected.get("code").asString());
        assertEquals(confirmed,db.queryForList(versions));
        await(request(current,empty,200),"Concluído");
        var copies = request("",null,200).get("lastCopies");
        assertEquals("COPY_MISMATCH",copies.valueStream().filter(e -> active.equals(e.get("key").asString()))
                .findFirst().orElseThrow().get("code").asString());
        assertEquals("VERIFIED",copies.valueStream().filter(e -> previous.equals(e.get("key").asString()))
                .findFirst().orElseThrow().get("code").asString());
        var managed = archive.managedDirectory().resolve(selected.hash()+".zip");
        Files.write(managed,new byte[]{1,2,3});
        assertEquals("MISMATCH",await(request(current,empty,200),"Divergência").get("code").asString());
        await(request(current+renamed,older,200),"Divergência");
        assertEquals(List.of("VERIFIED","MISMATCH"),db.queryForList(
                "select integrity from cotahist_versions where archive_year=2022 order by archive_stamp",String.class));
        assertEquals(7,db.queryForObject("select count(*) from cotahist_activity where archive_year=2022 and terminal",Integer.class));
        assertEquals(selected,store.active(2022).orElseThrow());
        assertEquals(before,db.queryForList(quotes));
    }

    @Test void upgradeFromV27KeepsUnhashedLegacyRows() {
        var ds = Objects.requireNonNull(db.getDataSource());
        Flyway.configure().dataSource(ds).schemas("legacy").target("27").load().migrate();
        db.update("insert into legacy.cotahist_imports(symbol,archive_year,archive_stamp,archive_size) values ('TEST3',2024,120,80)");
        db.update("insert into legacy.cotahist_quotes select id,'2024-01-03',2.35 from legacy.cotahist_imports");
        Flyway.configure().dataSource(ds).schemas("legacy").load().migrate();
        assertEquals(1,db.queryForObject("select count(*) from legacy.cotahist_versions where active and sha256 is null",Integer.class));
        assertEquals(1,db.queryForObject("select count(*) from legacy.cotahist_quotes where close_price=2.35",Integer.class));
    }
}
