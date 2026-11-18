package com.investmanager.api.portfoliohistory.service;

import com.investmanager.api.income.Income;
import com.investmanager.api.transaction.Transaction;
import org.junit.jupiter.api.Test;
import java.time.LocalDate;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PortfolioActivityStartDateTest {
    @Test void picksOldestPersistedB3MovementRegardlessOfListOrder() {
        Transaction trade = mock(Transaction.class);
        Income event = mock(Income.class);
        when(trade.getTransactionDate()).thenReturn(LocalDate.of(2020, 3, 11));
        when(event.getPaymentDate()).thenReturn(LocalDate.of(2019, 11, 14));
        assertEquals(LocalDate.of(2019, 11, 14),
                PortfolioActivityStartDate.earliest(List.of(trade), List.of(event)));
    }

    @Test void neverInventsOpeningOrDateForEmptyPortfolio() {
        assertNull(PortfolioActivityStartDate.earliest(List.of(), List.of()));
    }

    @Test void usesOldestTradeWhenNoIncomeRecorded() {
        Transaction trade = mock(Transaction.class);
        when(trade.getTransactionDate()).thenReturn(LocalDate.of(2020, 3, 11));
        assertEquals(LocalDate.of(2020, 3, 11),
                PortfolioActivityStartDate.earliest(List.of(trade), List.of()));
    }
}
