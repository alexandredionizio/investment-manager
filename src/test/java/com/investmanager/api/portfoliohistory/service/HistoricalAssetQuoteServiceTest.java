package com.investmanager.api.portfoliohistory.service;

import com.investmanager.api.asset.*;
import com.investmanager.api.income.repository.IncomeRepository;
import com.investmanager.api.portfolio.Portfolio;
import com.investmanager.api.portfoliohistory.model.PortfolioHistoryGranularity;
import com.investmanager.api.quote.service.HistoricalQuoteService;
import com.investmanager.api.transaction.*;
import com.investmanager.api.valuation.*;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HistoricalAssetQuoteServiceTest {
    private final HistoricalQuoteService stocks = mock(HistoricalQuoteService.class);
    private final ValuationContractService contracts = mock(ValuationContractService.class);
    private final FixedIncomeCalculator fixed = mock(FixedIncomeCalculator.class);
    private final TreasuryHistoricalCsvProvider treasury = mock(TreasuryHistoricalCsvProvider.class);
    private final IncomeRepository incomes = mock(IncomeRepository.class);
    private final CryptoHistoricalQuoteProvider cryptos = mock(CryptoHistoricalQuoteProvider.class);
    private final HistoricalAssetQuoteService service = new HistoricalAssetQuoteService(stocks, contracts, fixed, treasury, incomes, cryptos);
    private final LocalDate start = LocalDate.of(2026,11,10);
    private final LocalDate end = LocalDate.of(2026,11,12);

    private Asset asset(AssetType type) {
        Asset result=mock(Asset.class);
        when(result.getType()).thenReturn(type);
        when(result.getId()).thenReturn(9L);
        return result;
    }
    private Transaction purchase(Asset asset) {
        return new Transaction(new Portfolio(),asset,TransactionType.BUY,
                new BigDecimal("5"),new BigDecimal("100"),start);
    }
    @Test void newlyOpenedTickerWithoutQuotesCanLimitButNeverExtendCoverage() {
        var stock = asset(AssetType.STOCK);
        when(stock.getTicker()).thenReturn("NEWX3");
        var daily = PortfolioHistoryGranularity.DAILY;
        when(stocks.getHistoricalQuotes("NEWX3",start,end,daily))
                .thenThrow(new com.investmanager.api.quote.exception.QuoteNotFoundException("NEWX3"))
                .thenThrow(new com.investmanager.api.shared.integration.ExternalIntegrationException(504,"timeout"));
        assertTrue(service.quotes(1L,stock,List.of(purchase(stock)),start,end,daily).isEmpty());
        assertThrows(com.investmanager.api.shared.integration.ExternalIntegrationException.class,
                () -> service.quotes(1L,stock,List.of(purchase(stock)),start,end,daily));
    }

    @Test void batchesOnlyExchangeTradedAssetsWithoutCallingOtherProviders() {
        var stock = asset(AssetType.STOCK);
        var fii = asset(AssetType.FII);
        var etf = asset(AssetType.ETF);
        when(stock.getTicker()).thenReturn("PETR4");
        when(fii.getTicker()).thenReturn("KNRI11");
        when(etf.getTicker()).thenReturn("BOVA11");
        service.prepare(List.of(stock, fii, etf, asset(AssetType.CRYPTO),
                asset(AssetType.FIXED_INCOME), asset(AssetType.TREASURE)), start, end);
        verify(stocks).prepareHistoricalQuotes(List.of("PETR4", "KNRI11", "BOVA11"), start, end);
        verifyNoMoreInteractions(stocks);
        verifyNoInteractions(contracts, fixed, treasury, incomes, cryptos);
    }
    @Test void cryptoUsesOnlyCoinGeckoHistoryAndNeverBrapi() {
        Asset asset=asset(AssetType.CRYPTO);
        when(asset.getTicker()).thenReturn("ETH");
        var recorded=List.of(new com.investmanager.api.quote.model.HistoricalQuote(start,new BigDecimal("12000")));
        when(cryptos.quotes(SupportedCryptocurrency.ETH,start,end)).thenReturn(recorded);
        assertEquals(recorded,service.quotes(1L,asset,List.of(purchase(asset)),start,end,PortfolioHistoryGranularity.DAILY));
        verifyNoInteractions(stocks,contracts,treasury,fixed);
    }
    @Test void soldInstrumentDoesNotRequestCurrentPricesEvenWithAFutureRepurchase() {
        Asset stock = asset(AssetType.STOCK);
        when(stock.getTicker()).thenReturn("TEST11");
        LocalDate soldOn = start.plusDays(1);
        var sale = new Transaction(new Portfolio(), stock, TransactionType.SELL,
                new BigDecimal("5"), new BigDecimal("100"), soldOn);
        var future = new Transaction(new Portfolio(), stock, TransactionType.BUY,
                new BigDecimal("5"), new BigDecimal("100"), end.plusDays(1));
        service.quotes(1L, stock, List.of(purchase(stock), sale, future), start, end, PortfolioHistoryGranularity.DAILY);
        verify(stocks).getHistoricalQuotes("TEST11", start, soldOn, PortfolioHistoryGranularity.DAILY);
        verifyNoMoreInteractions(stocks);
    }

    @Test void partiallySoldInstrumentStillRequiresPricesThroughTheRequestedEnd() {
        Asset stock = asset(AssetType.STOCK);
        when(stock.getTicker()).thenReturn("TEST11");
        var sale = new Transaction(new Portfolio(), stock, TransactionType.SELL,
                new BigDecimal("2"), new BigDecimal("100"), start.plusDays(1));
        service.quotes(1L, stock, List.of(purchase(stock), sale), start, end, PortfolioHistoryGranularity.DAILY);
        verify(stocks).getHistoricalQuotes("TEST11", start, end, PortfolioHistoryGranularity.DAILY);
    }
    @Test void rejectsUnsupportedCryptoWithoutRequestingStockHistory() {
        Asset asset=asset(AssetType.CRYPTO);
        when(asset.getTicker()).thenReturn("SOL");
        assertThrows(ValuationUnavailableException.class, () -> service.quotes(1L,asset,List.of(),start,end,PortfolioHistoryGranularity.DAILY));
        verifyNoInteractions(stocks,cryptos);
    }
    @Test void usesContractualDailySeriesForFixedIncomeWithoutCallingStockQuotes() {
        Asset asset=asset(AssetType.FIXED_INCOME);
        var terms=new ValuationTerms(ValuationTerms.Instrument.CDB,ValuationTerms.RateType.PRE_FIXED,
                new BigDecimal("10"),null,ValuationTerms.DayCount.ACT_365,
                start,LocalDate.of(2029,1,1),null,null,true,true);
        when(contracts.find(1L,9L)).thenReturn(terms);
        when(fixed.factorSeries(eq(terms),anyList())).thenReturn(Map.of(
                start,BigDecimal.ONE,start.plusDays(1),new BigDecimal("1.001"),end,new BigDecimal("1.002")));
        var quotes=service.quotes(1L,asset,List.of(purchase(asset)),start,end,PortfolioHistoryGranularity.DAILY);
        assertEquals(3,quotes.size());
        assertEquals(0,new BigDecimal("100.200000000000").compareTo(quotes.getLast().closePrice()));
        verifyNoInteractions(stocks,treasury);
    }
    @Test void treasuryWithoutCouponsUsesOfficialHistoryMatchingMaturity() {
        Asset asset=asset(AssetType.TREASURE);
        var terms=new ValuationTerms(ValuationTerms.Instrument.TESOURO_PREFIXADO,null,null,null,null,
                null,LocalDate.of(2029,1,1),null,null,true,null);
        when(contracts.find(1L,9L)).thenReturn(terms);
        when(treasury.quotes(ValuationTerms.Instrument.TESOURO_PREFIXADO,LocalDate.of(2029,1,1),start,end))
                .thenReturn(List.of(new com.investmanager.api.quote.model.HistoricalQuote(start,new BigDecimal("800"))));
        service.quotes(1L,asset,List.of(purchase(asset)),start,end,PortfolioHistoryGranularity.WEEKLY);
        verify(treasury).quotes(ValuationTerms.Instrument.TESOURO_PREFIXADO,LocalDate.of(2029,1,1),start,end);
        verifyNoInteractions(stocks,fixed);
    }
    @Test void treasuryWithCouponsCannotInventUnrecordedCashFlows() {
        Asset asset=asset(AssetType.TREASURE);
        var terms=new ValuationTerms(ValuationTerms.Instrument.TESOURO_IPCA_JUROS,null,null,null,null,
                null,LocalDate.of(2029,1,1),null,null,true,null);
        when(contracts.find(1L,9L)).thenReturn(terms);
        assertThrows(ValuationUnavailableException.class,()->service.quotes(1L,asset,
                List.of(purchase(asset)),start,end,PortfolioHistoryGranularity.WEEKLY));
        verifyNoInteractions(stocks,treasury);
    }
}
