package com.investmanager.api.b3import;

import java.util.Locale;

/** Identifica apenas o sufixo F do mercado fracionário, sem reclassificar direitos ou opções. */
public final class B3TradingTicker {
    private B3TradingTicker() {}

    public static String catalogTicker(String original) {
        if (original == null) return "";
        String ticker = original.strip().toUpperCase(Locale.ROOT);
        // No fracionário, ITUB4F é negociado sobre ITUB4; nunca transforma ABCB2F em ABCB4.
        if (ticker.matches("[A-Z]{4}(3|4|5|6|11)F")) return ticker.substring(0, ticker.length() - 1);
        return ticker;
    }
}
