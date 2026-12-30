package com.investmanager.api.b3import;

import com.investmanager.api.asset.repository.AssetRepository;
import com.investmanager.api.asset.repository.AssetRepository.IncomeIdentity;
import com.investmanager.api.income.Income;
import com.investmanager.api.income.repository.IncomeRepository;
import com.investmanager.api.portfolio.exception.PortfolioNotFoundException;
import com.investmanager.api.portfolio.repository.PortfolioRepository;
import com.investmanager.api.position.service.PositionService;
import com.investmanager.api.transaction.*;
import com.investmanager.api.transaction.concurrency.PortfolioAssetLockManager;
import com.investmanager.api.transaction.repository.TransactionRepository;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.stream.Collectors;

import static com.investmanager.api.b3import.B3CorporateMovement.Kind;
import static com.investmanager.api.b3import.CorporateEffect.*;

@Service
public class B3CorporateService {
    public record Row(B3CorporateMovement source, Review review, Long assetId, String status, String reason,
                      State before, State after, CorporateEffect effect, String token) {}
    public record Preview(List<Row> rows, int ignored) {}
    public record Audit(long id, String fileName, OffsetDateTime appliedAt, OffsetDateTime reversedAt,
                        String reversalReason, Row row) {}
    private record Context(Map<String,List<IncomeIdentity>> identities, Map<Long,List<Transaction>> history,
                           Map<Long,List<Income>> incomes, Set<String> applied, String hash, Long portfolio) {}
    private final PortfolioRepository portfolios;
    private final TransactionRepository transactions;
    private final IncomeRepository incomes;
    private final AssetRepository assets;
    private final PortfolioAssetLockManager locks;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final com.investmanager.api.quote.service.B3TradingCalendar calendar;

    public B3CorporateService(PortfolioRepository portfolios, TransactionRepository transactions, IncomeRepository incomes,
                              AssetRepository assets, PortfolioAssetLockManager locks, JdbcTemplate jdbc,
                              ObjectMapper json, Clock clock, com.investmanager.api.quote.service.CotahistArchiveService archive) {
        this.portfolios = portfolios;
        this.transactions = transactions;
        this.incomes = incomes;
        this.assets = assets;
        this.locks = locks;
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
        this.calendar = archive.calendar();
    }

    private void owner(long portfolio, long user) {
        if (portfolios.findByIdAndUserId(portfolio, user).isEmpty()) throw new PortfolioNotFoundException(portfolio);
    }

    private static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private static String fingerprint(B3CorporateMovement source) {
        var key = source.date() + "|" + source.direction() + "|" + source.description() + "|" + source.product()
                + "|" + source.institution() + "|" + (source.quantity() == null ? "" : source.quantity().stripTrailingZeros())
                + "|" + (source.value() == null ? "" : source.value().stripTrailingZeros());
        return digest(B3IncomePreviewService.normalize(key).getBytes(StandardCharsets.UTF_8));
    }

    private static String code(String value) {
        return Objects.toString(value, "").strip().toUpperCase(Locale.ROOT);
    }

    private Review fields(B3CorporateMovement m, Review edit) {
        var symbol = B3IncomeClassification.ticker(m.product());
        return new Review(m.line(), edit == null || edit.kind() == null ? m.detected() : edit.kind(),
                edit == null || edit.date() == null ? m.date() : edit.date(),
                edit == null || code(edit.origin()).isEmpty() ? code(symbol) : code(edit.origin()),
                edit == null ? "" : code(edit.destination()),
                edit == null || edit.quantity() == null ? m.quantity() : edit.quantity(),
                edit == null ? null : edit.numerator(), edit == null ? null : edit.denominator(),
                edit == null ? null : edit.amount(), edit == null ? "" : Objects.toString(edit.document(),"").strip());
    }

    @Transactional(readOnly = true)
    public Preview preview(long portfolio, long user, MultipartFile file, Review review) {
        owner(portfolio, user);
        return evaluate(portfolio, file, review, false);
    }

    private Preview evaluate(long portfolio, MultipartFile file, Review review, boolean applying) {
        var reading = B3CorporateMovement.read(file);
        var rows = reading.rows();
        if (rows.isEmpty() && review == null) return new Preview(List.of(), reading.ignored());
        String hash;
        try { hash = digest(file.getBytes()); }
        catch (java.io.IOException ex) { throw new IllegalArgumentException("Não foi possível reler a movimentação."); }
        var codes = new HashSet<String>();
        var edits = new HashMap<Integer,Review>();
        var seen = new HashMap<String,Integer>();
        for (var row : rows) {
            var edit = fields(row, review != null && review.line() == row.line() ? review : null);
            edits.put(row.line(), edit);
            codes.add(edit.origin());
            codes.add(edit.destination());
            seen.merge(fingerprint(row), 1, Integer::sum);
        }
        if (review != null && !edits.containsKey(review.line())) throw conflict("Linha não encontrada na planilha.");
        var identities = B3IncomeClassification.identities(assets, codes.stream());
        if (applying) {
            var match = identities.getOrDefault(edits.get(review.line()).origin(), List.of());
            if (match.size() != 1) throw conflict("Identidade do ativo não confirmada.");
            locks.acquire(portfolio, match.getFirst().getAssetId());
        }
        var history = CorporateLedger.all(transactions,portfolio).stream().collect(Collectors.groupingBy(t -> t.getAsset().getId()));
        var credits = incomes.findByPortfolioIdOrderByPaymentDateAscIdAsc(portfolio).stream()
                .collect(Collectors.groupingBy(i -> i.getAsset().getId()));
        var applied = new HashSet<>(jdbc.queryForList(
                "SELECT fingerprint FROM corporate_events WHERE portfolio_id=? AND reversed_at IS NULL", String.class, portfolio));
        var context = new Context(identities, history, credits, applied, hash, portfolio);
        var result = new ArrayList<Row>();
        for (var source : rows) {
            if (review != null && source.line() != review.line()) continue;
            String key = fingerprint(source);
            var edit = edits.get(source.line());
            if (applied.contains(key) || seen.get(key) > 1) {
                result.add(new Row(source,edit,null,"DUPLICATE",applied.contains(key) ?
                        "Movimentação já aplicada." : "Linhas iguais no arquivo. Confirme a origem.",null,null,null,null));
            } else result.add(check(source, edit, context));
        }
        return new Preview(result, reading.ignored());
    }

    private Row check(B3CorporateMovement m, Review r, Context c) {
        var match = c.identities().getOrDefault(r.origin(),List.of());
        Long id = match.size() == 1 ? match.getFirst().getAssetId() : null;
        var history = id == null ? List.<Transaction>of() : c.history().getOrDefault(id,List.of());
        var earlier = history.stream().filter(t -> r.date() != null && t.getTransactionDate().isBefore(r.date())).toList();
        var balance = earlier.isEmpty() ? null : PositionService.balance(earlier.getFirst().getAsset(), earlier);
        var before = balance == null ? null : State.of(balance);
        String status = "PENDING";
        try {
            if (m.detected() == Kind.ASSIGNMENT) throw missing("Cessão de direitos não comprova exercício da subscrição.");
            if (m.detected() == Kind.UNEXERCISED) throw missing("Direitos não exercidos não geram novas unidades.");
            if (m.detected() == Kind.SPINOFF || r.kind() == Kind.SPINOFF)
                throw missing("Cisão exige identificação dos ativos e rateio documentado do custo.");
            if (m.detected() == Kind.RIGHT) throw missing("Direito ou recibo de subscrição não comprova exercício e crédito definitivo.");
            if (m.detected() == Kind.UNKNOWN) throw missing("Movimento não identificado. Confira o documento societário.");
            if (m.detected() == Kind.MERGER || r.kind() == Kind.MERGER)
                throw missing("Incorporação exige conciliar baixa, entrada, relação de troca e eventuais valores em dinheiro.");
            if (r.kind() == Kind.UPDATE) throw missing("Atualização sem natureza definida. Identifique o evento no comunicado.");
            if (m.detected() != r.kind() && m.detected() != Kind.UPDATE) {
                status = "INCOMPATIBLE";
                throw missing("Tipo incompatível com o movimento da B3.");
            }
            if (r.date() == null || r.date().isAfter(LocalDate.now(clock.withZone(ZoneId.of("America/Sao_Paulo")))))
                throw missing("Informe a data efetiva, sem antecipar eventos futuros.");
            if (!calendar.session(r.date())) throw missing("Informe a data efetiva de pregão conforme o comunicado.");
            if (id == null) throw missing("Ativo de origem sem identificação histórica única.");
            var instrument = match.getFirst();
            String original = B3IncomeClassification.ticker(m.product());
            if (!Set.of("STOCK","FII","ETF").contains(instrument.getAssetClass())
                    || original != null && !original.equals(r.origin()) && !original.equals(r.destination())
                    || r.origin().length() > 20 || r.destination().length() > 20) {
                status = "INCOMPATIBLE";
                throw missing("Classe ou ticker incompatível com o produto informado.");
            }
            if (r.kind() == Kind.TICKER) {
                var target = c.identities().getOrDefault(r.destination(),List.of());
                if (target.size() != 1 || !id.equals(target.getFirst().getAssetId()) || r.origin().equals(r.destination()))
                    throw missing("Confirme que os dois códigos são identificadores do mesmo instrumento.");
            } else if (!r.destination().isBlank() && !r.destination().equals(r.origin())) {
                status = "INCOMPATIBLE";
                throw missing("Mudança de instrumento exige conciliação de origem e destino.");
            }
            if (history.stream().anyMatch(t -> t.getType() == TransactionType.CORPORATE && t.getTransactionDate().equals(r.date()))) {
                status = "DUPLICATE";
                throw missing("Já existe um evento ativo para este instrumento nesta data.");
            }
            if (balance == null || balance.quantity().signum() <= 0) throw missing("Sem posição anterior comprovada. Complete o histórico.");
            if (history.stream().anyMatch(t -> t.getTransactionDate().equals(r.date()) ||
                    t.getType() == TransactionType.CORPORATE && t.getTransactionDate().isAfter(r.date())))
                throw missing("Há negociação na data ou evento posterior. Confira a ordem cronológica.");
            if (r.kind() != Kind.TICKER && !m.direction().equals(r.kind() == Kind.GROUP ? "debito" : "credito")) {
                status = "INCOMPATIBLE";
                throw missing("Sentido do lançamento incompatível com o efeito solicitado.");
            }
            var effect = CorporateEffect.calculate(r, balance, instrument.getAssetClass());
            if (r.kind() == Kind.EXERCISE && m.value() != null && m.value().compareTo(r.amount()) != 0)
                throw missing("O pagamento do exercício diverge do extrato.");
            if (r.kind() == Kind.AMORTIZATION && m.value() != null && m.value().compareTo(r.amount()) != 0)
                throw missing("O valor da devolução diverge do extrato.");
            if (r.kind() == Kind.EXERCISE && history.stream().anyMatch(t -> t.getType() == TransactionType.BUY
                    && t.getQuantity().compareTo(r.quantity()) == 0
                    && t.getUnitPrice().multiply(t.getQuantity()).compareTo(r.amount()) == 0
                    && !t.getTransactionDate().isBefore(r.date().minusDays(7))
                    && !t.getTransactionDate().isAfter(r.date().plusDays(7))))
                throw missing("Compra equivalente próxima ao exercício. Confira o possível lançamento em duplicidade.");
            var after = effect.after(balance);
            var qty = after.quantity();
            for (var t : history) if (t.getTransactionDate().isAfter(r.date())) {
                qty = qty.add(Transaction.signedQuantity(t));
                if (qty.signum() < 0) throw missing("O ajuste deixaria uma venda posterior sem saldo.");
            }
            for (var income : c.incomes().getOrDefault(id,List.of())) {
                if (effect.units().signum() != 0 && income.getBaseDate() != null && !income.getBaseDate().isBefore(r.date()))
                    throw missing("Revise o saldo usado por provento com data-base igual ou posterior.");
                if (effect.flow().signum() < 0 && r.date().equals(income.getPaymentDate())
                        && r.amount().compareTo(income.getTotalAmount()) == 0)
                    throw missing("Crédito equivalente já registrado como provento.");
            }
            if (r.document().length() < 4 || r.document().length() > 300)
                return new Row(m,r,id,status,"Informe a referência documental que comprova os dados.",before,after,effect,null);
            String token = digest(json.writeValueAsBytes(List.of(c.portfolio(),c.hash(),id,r,before,after,effect)));
            return new Row(m,r,id,"READY","Conferência concluída. Aguarda confirmação.",before,after,effect,token);
        } catch (IllegalArgumentException ex) {
            return new Row(m,r,id,status,ex.getMessage(),before,null,null,null);
        }
    }

    @Transactional
    public void confirm(long portfolio, long user, MultipartFile file, Review review, String token, boolean confirmed) {
        owner(portfolio, user);
        if (!confirmed || review == null || token == null) throw conflict("Confirmação explícita obrigatória.");
        var row = evaluate(portfolio,file,review,true).rows().getFirst();
        if (!"READY".equals(row.status()) || !token.equals(row.token()))
            throw conflict("Prévia alterada ou evento não elegível. Confira a linha novamente.");
        var e = row.effect();
        var r = row.review();
        String hash;
        try { hash = digest(file.getBytes()); }
        catch (java.io.IOException ex) { throw missing("Falha ao ler o arquivo."); }
        int saved = jdbc.update("""
                INSERT INTO corporate_events(portfolio_id,asset_id,effective_date,kind,source_ticker,destination,
                  units,cost,flow,source_filename,file_hash,excel_row,fingerprint,evidence,user_id)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
                """, portfolio,row.assetId(),r.date(),r.kind().name(),r.origin(),r.destination(),e.units(),e.cost(),
                e.flow(),file.getOriginalFilename(),hash,r.line(),fingerprint(row.source()),json.writeValueAsString(row),user);
        if (saved != 1) throw conflict("Evento já registrado.");
    }

    public List<Audit> audit(long portfolio, long user) {
        owner(portfolio,user);
        return jdbc.query("""
                SELECT id, source_filename, applied_at, reversed_at, reversal_reason, evidence
                FROM corporate_events WHERE portfolio_id=? AND user_id=? ORDER BY id DESC
                """, (rs,i) -> new Audit(rs.getLong(1), rs.getString(2),rs.getObject(3,OffsetDateTime.class),
                rs.getObject(4,OffsetDateTime.class),rs.getString(5),json.readValue(rs.getString(6), Row.class)),portfolio,user);
    }

    @Transactional
    public void reverse(long portfolio, long user, long event, String reason, boolean confirmed) {
        owner(portfolio,user);
        if (!confirmed || reason == null || reason.strip().length() < 5 || reason.length() > 300)
            throw conflict("Confirme o estorno e informe o motivo entre 5 e 300 caracteres.");
        var entry = transactions.adjustments(portfolio).stream().filter(a -> a.getId() == event)
                .findFirst().orElseThrow(() -> conflict("Evento não encontrado ou já estornado."));
        long asset = entry.getAssetId();
        locks.acquire(portfolio,asset);
        if (CorporateLedger.asset(transactions,portfolio,asset).stream().anyMatch(t -> t.getTransactionDate().isAfter(entry.getDay()))
                || incomes.findByPortfolioIdAndAssetIdOrderByBaseDateAscIdAsc(portfolio,asset).stream()
                .anyMatch(i -> i.getBaseDate() != null && !i.getBaseDate().isBefore(entry.getDay())))
            throw conflict("Há evento, negociação posterior ou provento dependente. Revise os vínculos antes do estorno.");
        int count = jdbc.update("""
                UPDATE corporate_events SET reversed_at=CURRENT_TIMESTAMP,reversed_by=?,reversal_reason=?
                WHERE id=? AND portfolio_id=? AND user_id=? AND reversed_at IS NULL
                """, user,reason.strip(),event,portfolio,user);
        if (count != 1) throw conflict("Evento já estornado.");
    }

    private static IllegalArgumentException missing(String message) { return new IllegalArgumentException(message); }
    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT,message); }
}
