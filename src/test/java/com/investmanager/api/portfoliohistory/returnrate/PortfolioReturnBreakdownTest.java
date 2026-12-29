package com.investmanager.api.portfoliohistory.returnrate;

import com.investmanager.api.asset.*;
import com.investmanager.api.income.*;
import com.investmanager.api.income.repository.IncomeRepository;
import com.investmanager.api.income.service.IncomePaymentPolicy;
import com.investmanager.api.portfolio.Portfolio;
import com.investmanager.api.portfolio.exception.PortfolioNotFoundException;
import com.investmanager.api.portfolio.repository.PortfolioRepository;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryPeriod;
import com.investmanager.api.portfoliohistory.service.*;
import com.investmanager.api.quote.model.HistoricalQuote;
import com.investmanager.api.quote.service.*;
import com.investmanager.api.transaction.Transaction;
import com.investmanager.api.transaction.repository.TransactionRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.security.core.Authentication;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static com.investmanager.api.transaction.TransactionType.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PortfolioReturnBreakdownTest {
    final LocalDate end = LocalDate.of(2026,12,18);
    final Clock clock = Clock.fixed(end.atTime(17,0).toInstant(ZoneOffset.UTC), B3TradingCalendar.ZONE);
    final B3TradingCalendar calendar = new B3TradingCalendar(clock,"");
    final PortfolioRepository portfolios = mock(PortfolioRepository.class);
    final TransactionRepository trades = mock(TransactionRepository.class);
    final IncomeRepository incomes = mock(IncomeRepository.class);
    final HistoricalQuoteService quotes = mock(HistoricalQuoteService.class);
    final HistoricalAssetQuoteService history = mock(HistoricalAssetQuoteService.class);
    final HistoricalAssetQuoteService.Batch batch = mock(HistoricalAssetQuoteService.Batch.class);
    final Authentication auth = mock(Authentication.class);
    final PortfolioReturnController controller;
    final Asset a = asset(1L, AssetType.STOCK);
    final Asset b = asset(2L, AssetType.FII);
    final Asset c = asset(3L, AssetType.STOCK);

    PortfolioReturnBreakdownTest() {
        var positions = new HistoricalPositionCalculator();
        var resolver = new HistoricalQuoteResolver();
        when(auth.getName()).thenReturn("11");
        when(portfolios.findByIdAndUserId(7L,11L)).thenReturn(Optional.of(mock(Portfolio.class)));
        when(quotes.calendar()).thenReturn(calendar);
        when(history.batch(eq(7L),anyList(),anyList())).thenReturn(batch);
        var engine = new PortfolioReturnService(portfolios,trades,incomes,quotes,
                new PortfolioHistoryDateGenerator(),new PortfolioHistoryDateRangeResolver(),positions,resolver,
                new PortfolioHistoricalValueCalculator(positions,resolver),new IncomePaymentPolicy(clock),history);
        controller = new PortfolioReturnController(engine);
    }

    private Asset asset(Long id, AssetType type) {
        var asset = mock(Asset.class);
        when(asset.getId()).thenReturn(id);
        when(asset.getTicker()).thenReturn("TEST" + id);
        when(asset.getType()).thenReturn(type);
        return asset;
    }

    private Transaction trade(Asset asset, int qty, int price, String day) {
        return new Transaction(null,asset,qty > 0 ? BUY : SELL,BigDecimal.valueOf(Math.abs(qty)),
                BigDecimal.valueOf(price),LocalDate.parse(day));
    }

    private List<HistoricalQuote> series(LocalDate from, LocalDate to, Asset asset) {
        return from.datesUntil(to.plusDays(1)).filter(calendar::session)
                .filter(day -> asset != a || day.isBefore(LocalDate.parse("2026-12-04")) || !day.isBefore(LocalDate.parse("2026-12-09")))
                .map(day -> new HistoricalQuote(day, new BigDecimal(asset != a ? "100"
                        : day.isBefore(LocalDate.parse("2025-12-01")) ? "100"
                        : day.isBefore(LocalDate.parse("2026-03-02")) ? "110"
                        : day.isBefore(LocalDate.parse("2026-12-10")) ? "121" : "133.10"))).toList();
    }

    @ParameterizedTest
    @CsvSource({"ONE_MONTH,0.2100000000","ONE_YEAR,0.3310000000","ALL,0.4641000000"})
    void compoundsOnlyActualExposuresAndIncludesPaidIncome(PortfolioHistoryPeriod period, BigDecimal expected) {
        // 10% in Dec/25, 10% in Mar/26, 10% cash yield and 10% after re-entry.
        // Both buys and both sales at the prevailing price have neutral flow effects.
        when(trades.findByPortfolioIdAndPortfolioUserIdOrderByTransactionDateAscIdAsc(7L,11L)).thenReturn(List.of(
                trade(a,10,100,"2025-10-01"),trade(a,10,121,"2026-12-01"),trade(a,-5,121,"2026-12-02"),
                trade(a,-15,121,"2026-12-04"),trade(a,10,121,"2026-12-09")));
        var detached = mock(Asset.class);
        when(detached.getId()).thenReturn(1L);
        when(detached.getType()).thenThrow(new IllegalStateException("detached"));
        when(incomes.findByPortfolioIdAndPortfolioUserIdOrderByPaymentDateAscIdAsc(7L,11L)).thenReturn(List.of(
                new Income(null,detached,IncomeType.DIVIDEND,new BigDecimal("12.10"),BigDecimal.valueOf(15),
                        LocalDate.parse("2026-11-30"),LocalDate.parse("2026-12-03"))));
        when(batch.load(eq(a),anyList(),any(),any())).thenAnswer(i -> series(i.getArgument(2),i.getArgument(3),a));
        var all = controller.returnsByClass(7L,period,auth).getBody();
        var stock = all.getFirst();
        assertEquals(expected,stock.totalReturn(),stock.reason());
        assertEquals(expected,stock.assets().getFirst().totalReturn());
        assertTrue(all.get(1).reason().contains("Sem posição"));
        verify(detached,never()).getType();
        verify(batch,times(1)).load(eq(a),anyList(),any(),any());
        verify(trades,times(1)).findByPortfolioIdAndPortfolioUserIdOrderByTransactionDateAscIdAsc(7L,11L);
        verify(incomes,times(1)).findByPortfolioIdAndPortfolioUserIdOrderByPaymentDateAscIdAsc(7L,11L);
    }

    @ParameterizedTest
    @CsvSource({"1,0.1000000000","2,0.0500000000"})
    void classIncludesPaidIncomeWithoutTradesButDoesNotAssignItToHeldAssets(int count, BigDecimal expected) {
        var moves = List.of(trade(c,1,100,"2026-12-10"), trade(asset(4L,AssetType.STOCK),1,100,"2026-12-10"));
        when(trades.findByPortfolioIdAndPortfolioUserIdOrderByTransactionDateAscIdAsc(7L,11L))
                .thenReturn(moves.subList(0,count));
        when(incomes.findByPortfolioIdAndPortfolioUserIdOrderByPaymentDateAscIdAsc(7L,11L)).thenReturn(List.of(
                new Income(null,a,IncomeType.DIVIDEND,BigDecimal.TEN,BigDecimal.ONE,end.minusDays(3),end),
                new Income(null,b,IncomeType.FII_INCOME,BigDecimal.ONE,BigDecimal.ONE,end.minusDays(3),end),
                new Income(null,a,IncomeType.DIVIDEND,BigDecimal.ONE,BigDecimal.ONE,end,end.plusDays(1))));
        when(batch.load(any(),anyList(),any(),any())).thenAnswer(i ->
                series(i.getArgument(2),i.getArgument(3),i.getArgument(0)));
        var all = controller.returnsByClass(7L,PortfolioHistoryPeriod.ALL,auth).getBody();
        var stock = all.getFirst();
        assertEquals(expected,stock.totalReturn());
        assertEquals(count,stock.assets().size());
        stock.assets().forEach(item -> assertEquals(0,item.totalReturn().signum()));
        assertTrue(all.get(1).reason().contains("Sem posição"));
        verify(batch,times(count)).load(any(),anyList(),any(),any());
    }

    @Test void missingDayBlocksTheClassButNotTheOtherPositionsOrGenuineZero() {
        when(trades.findByPortfolioIdAndPortfolioUserIdOrderByTransactionDateAscIdAsc(7L,11L)).thenReturn(List.of(
                trade(a,10,121,"2026-12-09"),trade(b,2,100,"2026-12-09"),trade(c,1,100,"2026-12-09")));
        when(batch.load(any(),anyList(),any(),any())).thenAnswer(i ->
                series(i.getArgument(2),i.getArgument(3),i.getArgument(0)).stream()
                        .filter(q -> i.getArgument(0)!=a || !q.date().equals(end.minusDays(1))).toList());
        var all = controller.returnsByClass(7L,PortfolioHistoryPeriod.ALL,auth).getBody();
        var stock = all.getFirst();
        assertNull(stock.totalReturn());
        assertTrue(stock.reason().contains("2026-12-17"));
        assertNull(stock.assets().getFirst().totalReturn());
        assertEquals(0,stock.assets().getLast().totalReturn().signum());
        assertEquals(0,all.get(1).totalReturn().signum());
        assertEquals("AVAILABLE",all.get(1).status());
    }

    @Test void aggregatesByValueAndDoesNotAverageRates() {
        when(trades.findByPortfolioIdAndPortfolioUserIdOrderByTransactionDateAscIdAsc(7L,11L)).thenReturn(List.of(
                trade(a,100,121,"2026-12-09"),trade(c,1210,100,"2026-12-09")));
        when(batch.load(any(),anyList(),any(),any())).thenAnswer(i -> series(i.getArgument(2),i.getArgument(3),i.getArgument(0)));
        var stock = controller.returnsByClass(7L,PortfolioHistoryPeriod.ALL,auth).getBody().getFirst();
        assertEquals(new BigDecimal("0.0090909091"),stock.totalReturn());
        assertEquals(new BigDecimal("0.1000000000"),stock.assets().getFirst().totalReturn());
    }

    @ParameterizedTest
    @CsvSource({"CRYPTO,2026-12-13", "FIXED_INCOME,2026-12-17", "TREASURE,2026-12-17"})
    void doesNotCarryAnOldPriceAcrossAMissingRequiredDate(AssetType type, LocalDate gap) {
        var instrument = asset(4L,type);
        when(trades.findByPortfolioIdAndPortfolioUserIdOrderByTransactionDateAscIdAsc(7L,11L))
                .thenReturn(List.of(trade(instrument,1,100,"2026-12-09")));
        when(batch.load(eq(instrument),anyList(),any(),any())).thenReturn(
                LocalDate.parse("2026-12-09").datesUntil(end.plusDays(1)).filter(d -> !d.equals(gap))
                        .map(d -> new HistoricalQuote(d,BigDecimal.TEN)).toList());
        var result = controller.returnsByAsset(7L,4L,PortfolioHistoryPeriod.ALL,auth).getBody();
        assertEquals("UNAVAILABLE", result.status());
        assertTrue(result.reason().contains(gap.toString()));
        assertNull(result.totalReturn());
    }

    @Test void providerFailureIsDistinctFromNoExposureAndDoesNotLeakDetails() {
        var crypto = asset(4L,AssetType.CRYPTO);
        when(trades.findByPortfolioIdAndPortfolioUserIdOrderByTransactionDateAscIdAsc(7L,11L)).thenReturn(List.of(
                trade(a,2,100,"2025-12-01"),trade(a,-2,100,"2025-12-02"),trade(crypto,1,100,"2026-12-09")));
        when(batch.load(eq(crypto),anyList(),any(),any())).thenThrow(
                new com.investmanager.api.shared.integration.ExternalIntegrationException(504,"private"));
        var all = controller.returnsByClass(7L,PortfolioHistoryPeriod.ONE_MONTH,auth).getBody();
        assertTrue(all.getFirst().reason().contains("Sem posição"));
        var result = all.stream().filter(row -> row.assetClass()==AssetType.CRYPTO).findFirst().orElseThrow();
        assertTrue(result.reason().contains("Falha na consulta"));
        assertFalse(result.reason().contains("private"));
        assertEquals(end.minusMonths(1),result.startDate());
        assertEquals(end,result.endDate());
        verify(batch,never()).load(eq(a),anyList(),any(),any());
    }

    @ParameterizedTest
    @CsvSource({"ONE_MONTH,1,90,-0.1000000000","ONE_YEAR,2,100,0.0000000000","ALL,3,110,0.1000000000"})
    void tailUsesRequestedWindowAndIgnoresSubsequentMovements(PortfolioHistoryPeriod period,
            int missing, int price, BigDecimal expected) {
        var cutoff = end.minusDays(missing);
        var first = LocalDate.parse("2025-09-01");
        when(trades.findByPortfolioIdAndPortfolioUserIdOrderByTransactionDateAscIdAsc(7L,11L)).thenReturn(List.of(
                trade(c,10,100,first.toString()), trade(c,-5,999,end.toString()),trade(c,2,1,end.toString())));
        when(incomes.findByPortfolioIdAndPortfolioUserIdOrderByPaymentDateAscIdAsc(7L,11L)).thenReturn(List.of(
                new Income(null,c,IncomeType.DIVIDEND, BigDecimal.TEN,BigDecimal.TEN,cutoff,end)));
        when(batch.load(eq(c), anyList(), any(), any())).thenAnswer(i -> i.<LocalDate>getArgument(2)
                .datesUntil(cutoff.plusDays(1)).filter(calendar::session)
                .map(d -> new HistoricalQuote(d,BigDecimal.valueOf(d.equals(cutoff) ? price : 100))).toList());
        var stock = controller.returnsByClass(7L,period,auth).getBody().getFirst();
        assertEquals("PARTIAL",stock.status());
        assertEquals(expected,stock.totalReturn());
        assertEquals(cutoff,stock.endDate());
        assertEquals(cutoff.plusDays(1),stock.interruption().date());
        assertEquals("TEST3",stock.interruption().ticker());
        var requested = period == PortfolioHistoryPeriod.ALL ? first :
                period == PortfolioHistoryPeriod.ONE_YEAR ? end.minusYears(1) : end.minusMonths(1);
        assertEquals(requested,stock.startDate());
        assertEquals(requested,stock.requested().startDate());
        assertEquals(end,stock.requested().endDate());
        assertEquals(stock.assets().getFirst(),controller.returnsByAsset(7L,3L,period,auth).getBody());
    }

    @Test void commonCutoffWithinClassAndAutomaticRecoveryWhenTailArrives() {
        when(trades.findByPortfolioIdAndPortfolioUserIdOrderByTransactionDateAscIdAsc(7L,11L)).thenReturn(List.of(
                trade(a,10,100,"2026-12-09"), trade(b,1,100,"2026-12-09"),trade(c,10,100,"2026-12-09")));
        var complete = new java.util.concurrent.atomic.AtomicBoolean();
        when(batch.load(any(),anyList(),any(),any())).thenAnswer(i -> {
            Asset target = i.getArgument(0);
            var stop = complete.get() ? end : end.minusDays(target == a ? 2 : target == b ? 0 : 1);
            return i.<LocalDate>getArgument(2).datesUntil(stop.plusDays(1)).filter(calendar::session)
                    .map(d -> new HistoricalQuote(d, BigDecimal.valueOf(d.isBefore(end.minusDays(2)) ? 100
                            : target == a ? 110 : d.isAfter(end.minusDays(2)) ? 130 : 100))).toList();
        });
        var rows = controller.returnsByClass(7L,PortfolioHistoryPeriod.ALL,auth).getBody();
        assertEquals("AVAILABLE",rows.get(1).status());
        var stock = rows.getFirst();
        assertEquals(end.minusDays(2),stock.endDate());
        assertEquals(end.minusDays(1),stock.assets().getLast().endDate());
        assertEquals(new BigDecimal("0.0500000000"),stock.totalReturn());
        assertEquals("PARTIAL",stock.status());
        complete.set(true);
        stock = controller.returnsByClass(7L,PortfolioHistoryPeriod.ALL,auth).getBody().getFirst();
        assertEquals("AVAILABLE",stock.status());
        assertNull(stock.interruption());
        assertEquals(end,stock.endDate());
        assertEquals(new BigDecimal("0.2000000000"),stock.totalReturn());
    }

    @Test void oneOpeningPriceDoesNotEstablishReturn() {
        when(trades.findByPortfolioIdAndPortfolioUserIdOrderByTransactionDateAscIdAsc(7L,11L))
                .thenReturn(List.of(trade(c,10,100,"2026-12-17")));
        when(batch.load(eq(c),anyList(),any(),any())).thenReturn(List.of(new HistoricalQuote(end.minusDays(1),BigDecimal.TEN)));
        var stock = controller.returnsByClass(7L,PortfolioHistoryPeriod.ALL,auth).getBody().getFirst();
        assertEquals("UNAVAILABLE",stock.status());
        assertNull(stock.totalReturn());
    }

    @Test void newHoldingAfterCutoffHasNoReturnAndDoesNotSuppressPriorClassHistory() {
        when(trades.findByPortfolioIdAndPortfolioUserIdOrderByTransactionDateAscIdAsc(7L,11L)).thenReturn(List.of(
                trade(a,10,121,"2026-12-09"), trade(c,100,999,"2026-12-18")));
        when(batch.load(eq(a),anyList(),any(),any())).thenAnswer(i -> series(i.getArgument(2),end.minusDays(2),a));
        when(batch.load(eq(c),anyList(),any(),any())).thenReturn(List.of());
        var stock = controller.returnsByClass(7L,PortfolioHistoryPeriod.ALL,auth).getBody().getFirst();
        assertEquals("PARTIAL",stock.status());
        assertEquals(end.minusDays(2),stock.endDate());
        assertEquals(new BigDecimal("0.1000000000"),stock.totalReturn());
        assertEquals("UNAVAILABLE",stock.assets().getLast().status());
        assertNull(stock.assets().getLast().totalReturn());
    }

    @Test void unauthorizedPortfolioCannotLoadAnySnapshot() {
        assertThrows(PortfolioNotFoundException.class, () -> controller.returnsByClass(8L,PortfolioHistoryPeriod.ALL,auth));
        assertThrows(PortfolioNotFoundException.class, () -> controller.returnsByAsset(8L,1L,PortfolioHistoryPeriod.ALL,auth));
        verifyNoInteractions(trades,incomes,history);
    }
}
