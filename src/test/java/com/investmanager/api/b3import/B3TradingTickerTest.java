package com.investmanager.api.b3import;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class B3TradingTickerTest {
    @Test void resolvesFractionalLotsWithoutRewritingRights() {
        assertEquals("ABCB4", B3TradingTicker.catalogTicker(" abcb4f "));
        assertEquals("BOVA11", B3TradingTicker.catalogTicker("BOVA11F"));
        assertEquals("ABCB2F", B3TradingTicker.catalogTicker("ABCB2F"));
        assertEquals("ITUB4", B3TradingTicker.catalogTicker("ITUB4"));
    }
}
