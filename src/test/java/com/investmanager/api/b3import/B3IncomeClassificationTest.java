package com.investmanager.api.b3import;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class B3IncomeClassificationTest {
    @Test void unitRequiresRegisteredSpeciesAndStockClass() {
        assertTrue(B3IncomeClassification.isUnit("STOCK","TAESA UNT N2"));
        assertTrue(B3IncomeClassification.isUnit("STOCK","Sanepar Unit"));
        assertFalse(B3IncomeClassification.isUnit("STOCK","TAEE11"));
        assertFalse(B3IncomeClassification.isUnit("STOCK","UNITED ON"));
        assertFalse(B3IncomeClassification.isUnit("STOCK",null));
        assertFalse(B3IncomeClassification.isUnit("ETF","Teste UNIT"));
        assertFalse(B3IncomeClassification.isUnit("FII","Teste UNT"));
    }

    @Test void matrixUsesOnlyCompatibleEvidence() {
        assertEquals("JCP",B3IncomeClassification.movement("  Juros   SOBRE o capital próprio "));
        assertEquals("DIVIDEND",B3IncomeClassification.movement("DividEndos"));
        assertNull(B3IncomeClassification.movement("Dividendo ou JCP"));
        assertEquals("UNSUPPORTED",B3IncomeClassification.decide("ETF","DIVIDEND",null).status());
        assertEquals("INCOMPATIBLE",B3IncomeClassification.decide("FII","JCP",null).status());
        assertEquals("FII_INCOME",B3IncomeClassification.decide("FII","REVIEW",null).type());
        assertNull(B3IncomeClassification.decide("STOCK","DIVIDEND","JCP").type());
        assertNull(B3IncomeClassification.decide("STOCK",null,"DIVIDEND").type());
        assertNull(B3IncomeClassification.ticker("TEST3 TEST4"));
        assertEquals("B3SA3",B3IncomeClassification.ticker("B3SA3 - B3"));
    }
}
