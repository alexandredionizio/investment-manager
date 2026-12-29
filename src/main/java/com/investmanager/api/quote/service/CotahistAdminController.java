package com.investmanager.api.quote.service;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import static com.investmanager.api.quote.service.CotahistCatalog.Operation;
import static com.investmanager.api.quote.service.CotahistCatalog.Version;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import static com.investmanager.api.quote.service.CotahistQuoteStore.Snapshot;

@RestController
@RequestMapping("/api/v1")
class CotahistAdminController {
    private static final String ROOT = "/admin/cotahist";
    private final CotahistCatalog catalog;
    private final CotahistArchiveService archive;
    private final CotahistValidator validator;
    private final CotahistCoverage coverage;
    private final long limit;
    private final Clock clock;
    @Value("${investment.cotahist.symbols:2048}")
    private int maxSymbols;
    @Value("${investment.cotahist.preview-seconds:1200}")
    private int ttl;
    private Job current;
    private static final Set<String> DONE = Set.of("Concluído","Falha","Cancelado","Informação","Expirada","Rejeitado","Divergência");

    CotahistAdminController(CotahistCatalog catalog, CotahistArchiveService archive, CotahistValidator validator,
                            CotahistCoverage coverage, @Value("${investment.cotahist.bytes:268435456}") long limit,
                            Clock clock) {
        this.catalog = catalog;
        this.archive = archive;
        this.validator = validator;
        this.coverage = coverage;
        this.limit = limit;
        this.clock = clock;
    }

    @GetMapping("/permissions/cotahist")
    boolean allowed(Authentication auth) {
        return auth.getAuthorities().stream().anyMatch(a -> "COTAHIST_ADMIN".equals(a.getAuthority()));
    }

    record Dashboard(List<CotahistCatalog.Version> versions, List<CotahistCatalog.Event> history, long limit, State pending, int currentYear,
                     List<CotahistCatalog.Event> lastCopies) {}

    @GetMapping(ROOT)
    Dashboard dashboard(Authentication auth) {
        return new Dashboard(catalog.versions(), catalog.history(), limit, pending(auth), currentYear(), catalog.lastCopies());
    }


    private int currentYear() { return LocalDate.now(clock.withZone(B3TradingCalendar.ZONE)).getYear(); }

    private synchronized State pending(Authentication auth) {
        if (current == null || current.op.actor() != Long.parseLong(auth.getName())) return null;
        checkExpiry(current);
        return DONE.contains(current.phase) ? null : current.state();
    }

    record State(UUID id, int year, String name, boolean restore, String phase, String error,
                 CotahistCoverage.Comparison preview, String code, Instant expiresAt,
                 long validationMs, long comparisonMs, String verificationKey) {}
    record Confirmation(boolean confirmed) {}

    private static final class Job {
        final Operation op;
        final int year;
        final boolean restore;
        volatile String phase = "Recebido";
        String error, hash, code;
        Instant expiresAt;
        long validationMs, comparisonMs;
        Path temp;
        Snapshot base, target;
        Set<String> symbols;
        CotahistValidator.Data before, after;
        CotahistCoverage.Comparison preview;

        Job(Operation op, boolean restore) {
            this.op = op;
            year = op.year();
            this.restore = restore;
        }

        State state() {
            var status = phase;
            return new State(op.id(), year, op.name(), restore, status, error,
                    "Prévia disponível".equals(status) ? preview : null, code, expiresAt, validationMs, comparisonMs,
                    restore ? null : op.key());
        }

        void discard() {
            if (temp != null) {
                try { Files.deleteIfExists(temp); }
                catch (IOException ignored) { temp.toFile().deleteOnExit(); }
            }
            before = after = null;
            preview = null;
        }
    }

    private Path temporary(Operation op) {
        return archive.managedDirectory().resolve("upload-" + op.id() + ".part");
    }

    @EventListener(ApplicationReadyEvent.class)
    synchronized void recover() throws IOException {
        for (var op : catalog.unfinished()) {
            if (current != null && current.op.id().equals(op.id())) continue;
            Files.deleteIfExists(temporary(op));
            catalog.audit(op, null, "Recuperação", "Operação interrompida. Seleção persistida preservada. Refaça a prévia.",
                    "RECOVERED", "WARNING", 0, true);
        }
    }

    private synchronized Job reserve(Authentication auth, int year, String name, String key, String action) {
        if (year < 1986 || year > currentYear()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        if (current != null) {
            checkExpiry(current);
            if (!DONE.contains(current.phase)) throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        boolean safe = name.length() <= 180 && name.matches("(?iu)[\\p{L}0-9 _().-]+") && !name.contains("..");
        var op = new Operation(UUID.randomUUID(), year, safe ? name : "Arquivo", Long.parseLong(auth.getName()), key);
        var job = new Job(op, action.equals("Restauração"));
        catalog.audit(op, null, action, "Solicitação recebida.", "STARTED", "INFO", null, false);
        current = job;
        if (!safe || !name.toLowerCase(Locale.ROOT).endsWith(".zip"))
            finish(job, "Rejeitado", "INVALID_NAME", safe ? "Extensão inválida. Selecione um arquivo ZIP."
                    : "Nome de arquivo inválido. Use letras, números, espaços, hífen ou sublinhado.", "WARNING");
        return job;
    }

    @PostMapping(value = ROOT + "/{year}/preview", consumes = "application/zip")
    State upload(Authentication auth, @PathVariable int year, @RequestParam String name, HttpServletRequest request) {
        return receive(reserve(auth, year, name, null, "Importação"), request, null);
    }

    private Version version(int year, String key) {
        return catalog.versions().stream().filter(v -> v.year() == year && v.key().equals(key))
                .findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @PostMapping(ROOT + "/{year}/verify/{key}")
    State verify(Authentication auth, @PathVariable int year, @PathVariable String key,
                 @RequestParam(required=false) String name, HttpServletRequest request) {
        var v = version(year, key);
        boolean external = name != null || request.getContentLengthLong() > 0 || request.getHeader("Transfer-Encoding") != null;
        var job = reserve(auth, year, external ? Objects.requireNonNullElse(name, "") : v.name(), key,
                external ? CotahistCatalog.EXTERNAL_CHECK : "Verificação local");
        if (DONE.contains(job.phase)) return job.state();
        if (external) return receive(job, request, v);
        Thread.startVirtualThread(() -> {
            try {
                var path = v.sha256() == null ? archive.archivePath(year)
                        : archive.managedDirectory().resolve(v.sha256() + ".zip");
                if (!v.fileAvailable() || path == null || !Files.isRegularFile(path)) {
                    finish(job, "Rejeitado", "UNAVAILABLE", "Arquivo indisponível. Selecione uma cópia original.", "WARNING");
                    return;
                }
                if (Files.size(path) > limit) throw new IllegalArgumentException("ZIP acima do limite de envio.");
                try (var in = Files.newInputStream(path)) { copy(job, in); }
                verifyCopy(job, v, false);
            } catch (Exception ex) { reject(job, ex); }
        });
        return job.state();
    }

    private void copy(Job job, InputStream in) throws IOException {
        Files.createDirectories(archive.managedDirectory());
        job.temp = temporary(job.op);
        Files.createFile(job.temp);
        try (var out = new FileOutputStream(job.temp.toFile())) {
            job.hash = CotahistValidator.transfer(in, out, limit);
            out.getFD().sync();
        }
    }

    private State receive(Job job, HttpServletRequest request, Version verify) {
        if (DONE.contains(job.phase)) return job.state();
        try {
            if (request.getContentLengthLong() > limit) throw new IllegalArgumentException("ZIP acima do limite de envio.");
            copy(job, request.getInputStream());
            if (verify != null) {
                Thread.startVirtualThread(() -> {
                    try { verifyCopy(job, verify, true); }
                    catch (Exception ex) { reject(job, ex); }
                });
                return job.state();
            }
            var known = catalog.versions().stream().filter(v -> job.hash.equals(v.sha256())).findFirst();
            if (known.isPresent()) {
                var v = known.get();
                CotahistValidator.checkYear(v.year(), job.year);
                if (v.active()) identical(job);
                else finish(job, "Informação", "KNOWN", "Esta versão já existe. Use Restaurar versão.", "INFO");
            } else {
                job.target = new Snapshot(0, Files.size(job.temp), job.hash);
                Thread.startVirtualThread(() -> prepare(job));
            }
        } catch (Exception ex) { reject(job, ex); }
        return job.state();
    }

    private void identical(Job job) {
        finish(job, "Informação", "IDENTICAL",
                "O arquivo selecionado é idêntico à versão atualmente ativa. Nenhuma atualização é necessária.", "INFO");
    }

    private void verifyCopy(Job job, Version v, boolean external) throws IOException {
        job.phase = "Verificação em andamento";
        var stored = catalog.stored(job.year, v.snapshot());
        if (stored.prices().size() > maxSymbols) throw new IllegalArgumentException("Limite de ativos excedido.");
        boolean matches = Files.size(job.temp) == v.size() && !stored.days().isEmpty()
                && (v.sha256() == null || v.sha256().equals(job.hash))
                && !stored.prices().values().stream().allMatch(Map::isEmpty)
                && identicalSeries(stored, validator.validate(job.temp, job.year, stored.prices().keySet()))
                && catalog.versions().stream().noneMatch(other -> !other.key().equals(v.key()) && job.hash.equals(other.sha256()));
        if (!matches && external) {
            finish(job, "Divergência", "COPY_MISMATCH",
                    "Cópia incompatível com esta versão. Confira o ano, o tamanho e as cotações. A integridade do arquivo armazenado foi preservada.",
                    "WARNING");
            return;
        }
        if (matches) matches = materialize(job);
        catalog.verify(job.op, v.snapshot(), stored, job.hash, matches);
        if (matches && v.active() && v.sha256() == null) archive.refresh(job.year, stored.days());
        job.discard();
        job.code = matches ? "VERIFIED" : "MISMATCH";
        job.error = matches ? null : "O arquivo armazenado diverge da versão selecionada. Confira a origem e as cotações.";
        job.phase = matches ? "Concluído" : "Divergência";
    }

    private static boolean identicalSeries(CotahistValidator.Data stored, CotahistValidator.Data parsed) {
        if (!parsed.conflicts().isEmpty() || !stored.days().equals(parsed.days())
                || !stored.prices().keySet().equals(parsed.prices().keySet())) return false;
        return stored.prices().entrySet().stream().allMatch(e -> {
            var series = parsed.prices().get(e.getKey());
            return series.keySet().equals(e.getValue().keySet()) && series.entrySet().stream()
                    .allMatch(p -> p.getValue().compareTo(e.getValue().get(p.getKey())) == 0);
        });
    }

    @PostMapping(ROOT + "/{year}/restore/{key}")
    State restore(Authentication auth, @PathVariable int year, @PathVariable String key) {
        var version = version(year, key);
        if (version.active()) throw new ResponseStatusException(HttpStatus.CONFLICT);
        var job = reserve(auth, year, version.name(), key, "Restauração");
        job.hash = version.sha256();
        job.target = version.snapshot();
        Thread.startVirtualThread(() -> prepare(job));
        return job.state();
    }

    private void prepare(Job job) {
        job.phase = "Validação em andamento";
        try {
            long start = System.nanoTime();
            job.base = catalog.active(job.year);
            job.symbols = catalog.instruments(job.year);
            if (job.symbols.size() > maxSymbols) throw new IllegalArgumentException("Limite de ativos excedido.");
            job.before = catalog.read(job.year, job.base, job.symbols);
            job.after = job.restore ? catalog.read(job.year, job.target, job.symbols)
                    : validator.validate(job.temp, job.year, job.symbols);
            if (job.restore && job.after.days().isEmpty()) throw new IllegalArgumentException("Versão sem pregões.");
            if (!job.restore && job.base != null && job.base.hash() == null && job.base.size() == job.target.size()) {
                var legacy = archive.archivePath(job.year);
                if (legacy != null && Files.getLastModifiedTime(legacy).toMillis() == job.base.stamp()
                        && job.hash.equals(CotahistValidator.digest(legacy)) && identicalSeries(job.before, job.after)) {
                    identical(job);
                    return;
                }
            }
            long compared = System.nanoTime();
            job.validationMs = (compared - start) / 1000000;
            job.preview = coverage.compare(job.year, job.before, job.after, job.restore);
            job.comparisonMs = (System.nanoTime() - compared) / 1000000;
            boolean loss = job.preview.missing() > 0 || !job.preview.lostDays().isEmpty();
            boolean conflict = job.preview.conflicts() > 0;
            job.code = conflict ? "CONFLICT" : loss ? "REDUCED" : "PREVIEW";
            catalog.audit(job.op, job.hash, job.restore ? "Prévia de restauração" : "Prévia de importação",
                    conflict ? "Registros conflitantes." : loss ? "Redução de cobertura." : job.preview.verdict(),
                    job.code, loss || conflict ? "WARNING" : "INFO", job.preview.changes().size(), false);
            job.expiresAt = clock.instant().plusSeconds(ttl);
            job.phase = "Prévia disponível";
            CompletableFuture.delayedExecutor(ttl, TimeUnit.SECONDS).execute(() -> checkExpiry(job));
        } catch (Exception ex) { reject(job, ex); }
    }

    private synchronized void checkExpiry(Job job) {
        if (job == current && "Prévia disponível".equals(job.phase) && !clock.instant().isBefore(job.expiresAt))
            finish(job, "Expirada", "EXPIRED", "Prévia expirada. Gere uma nova prévia.", "WARNING");
    }

    private Job owned(Authentication auth, UUID id) {
        if (current == null || !current.op.id().equals(id) || current.op.actor() != Long.parseLong(auth.getName()))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        checkExpiry(current);
        return current;
    }

    @GetMapping(ROOT + "/jobs/{id}")
    synchronized State status(Authentication auth, @PathVariable UUID id) {
        return owned(auth, id).state();
    }

    @DeleteMapping(ROOT + "/jobs/{id}")
    synchronized State cancel(Authentication auth, @PathVariable UUID id) {
        var job = owned(auth, id);
        if (!"Prévia disponível".equals(job.phase)) throw new ResponseStatusException(HttpStatus.CONFLICT);
        finish(job, "Cancelado", "DISCARDED", "Prévia descartada pelo usuário.", "INFO");
        return job.state();
    }

    @PostMapping(ROOT + "/jobs/{id}/confirm")
    synchronized State confirm(Authentication auth, @PathVariable UUID id, @RequestBody Confirmation request) {
        var job = owned(auth, id);
        if (!request.confirmed || !"Prévia disponível".equals(job.phase)
                || job.preview.verdict().equals("Importação bloqueada"))
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        catalog.audit(job.op, job.hash, "Ativação iniciada", "Troca autorizada.", "ACTIVATING", "INFO",
                job.preview.changes().size(), false);
        job.phase = job.restore ? "Restauração em andamento" : "Importação em andamento";
        Thread.startVirtualThread(() -> activate(job));
        return job.state();
    }

    private boolean materialize(Job job) throws IOException {
        if (job.hash == null) return true;
        var dest = archive.managedDirectory().resolve(job.hash + ".zip");
        if (!job.restore) {
            if (!job.hash.equals(CotahistValidator.digest(job.temp))) throw new IOException();
            if (Files.notExists(dest)) Files.move(job.temp, dest, StandardCopyOption.ATOMIC_MOVE);
        }
        return job.hash.equals(CotahistValidator.digest(dest));
    }

    private void activate(Job job) {
        try {
            if (!materialize(job)) throw new IOException();
            job.phase = "Atualização dos dados";
            catalog.activate(job.op, job.base, job.target, job.symbols, job.before, job.after, job.restore);
            archive.refresh(job.year, job.after.days());
            job.discard();
            job.phase = "Concluído";
        } catch (Exception ex) {
            try {
                var selected = catalog.active(job.year);
                if (!Objects.equals(job.base, selected))
                    archive.refresh(job.year, catalog.read(job.year, selected, Set.of()).days());
            } finally {
                finish(job, "Falha", "ACTIVATION_FAILED", "Ativação interrompida. Confira a versão ativa e refaça a prévia.", "ERROR");
            }
        }
    }

    private void reject(Job job, Exception ex) {
        String reason;
        if (ex.getClass() == IllegalArgumentException.class) reason = ex.getMessage();
        else if (ex instanceof java.util.zip.ZipException && String.valueOf(ex.getMessage()).contains("CRC"))
            reason = "CRC inválido. Baixe novamente o arquivo da B3.";
        else if (ex instanceof java.util.zip.ZipException || ex instanceof EOFException)
            reason = "ZIP corrompido. Baixe novamente o arquivo da B3.";
        else if (ex instanceof DateTimeException) reason = "Data inválida no arquivo anual.";
        else {
            finish(job, "Falha", "PROCESSING_FAILED", "Falha técnica inesperada. Consulte a atividade e tente novamente.", "ERROR");
            return;
        }
        finish(job, "Rejeitado", reason.startsWith("O arquivo selecionado pertence") ? "WRONG_YEAR" : "INVALID_FILE",
                reason, "WARNING");
    }

    private void finish(Job job, String phase, String code, String reason, String severity) {
        try {
            catalog.audit(job.op, job.hash, code.equals("IDENTICAL") ? "Histórico já atualizado" :
                    code.equals("COPY_MISMATCH") ? "Cópia incompatível" :
                    code.equals("DISCARDED") ? "Prévia descartada" : phase, reason, code, severity, 0, true);
            job.code = code;
            job.error = phase.equals("Informação") && code.equals("IDENTICAL") ? null : reason;
        } catch (RuntimeException unavailable) {
            job.code = "AUDIT_FAILED";
            job.error = "Falha ao registrar a operação. Confira a versão ativa.";
            phase = "Falha";
        } finally {
            job.discard();
            job.phase = phase;
        }
    }
}
