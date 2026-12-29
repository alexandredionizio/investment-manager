package com.investmanager.api.b3import;

import com.investmanager.api.asset.repository.AssetRepository;
import com.investmanager.api.asset.repository.AssetRepository.IncomeIdentity;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

record B3IncomeClassification(String status, String type, String reason) {
    private static final Pattern TICKER = Pattern.compile("(?:^|[^A-Z0-9])([A-Z][A-Z0-9]{3}[0-9]{1,2}[A-Z]?)(?=$|[^A-Z0-9])");

    // Explicit B3 species in the registered instrument name. Display only, never a classification input.
    private static final Pattern UNIT = Pattern.compile(" (?:UNIT|UNITS|UNT)(?: (?:NM|N1|N2|MA|MB))?$");

    static boolean isUnit(String assetClass, String name) {
        return "STOCK".equals(assetClass) && UNIT.matcher(normalize(name)).find();
    }

    static String ticker(String product) {
        var matcher = TICKER.matcher(normalize(product));
        if (!matcher.find()) return null;
        var first = matcher.group(1);
        return matcher.find() ? null : B3TradingTicker.catalogTicker(first);
    }

    static Map<String,List<IncomeIdentity>> identities(AssetRepository assets, Stream<String> products) {
        var codes = products.map(B3IncomeClassification::ticker).filter(Objects::nonNull).collect(Collectors.toSet());
        if (codes.isEmpty()) return Map.of();
        return assets.findIncomeIdentities(codes).stream().collect(Collectors.groupingBy(IncomeIdentity::getCode));
    }

    private static String normalize(String value) {
        return Normalizer.normalize(Objects.toString(value, ""), Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "").replaceAll("(?U)\\s+", " ").trim().toUpperCase(Locale.ROOT);
    }

    static String movement(String text) {
        return switch (normalize(text)) {
            case "DIVIDENDO", "DIVIDENDOS" -> "DIVIDEND";
            case "JUROS SOBRE CAPITAL PROPRIO", "JUROS SOBRE O CAPITAL PROPRIO", "JCP", "JSCP" -> "JCP";
            case "RENDIMENTO", "RENDIMENTOS" -> "REVIEW";
            default -> null;
        };
    }

    static B3IncomeClassification decide(String assetClass, String evidence, String choice) {
        if (!"STOCK".equals(assetClass) && !"FII".equals(assetClass))
            return new B3IncomeClassification("UNSUPPORTED", null, "Classe sem tipo de provento compatível.");
        if ("STOCK".equals(assetClass) && "REVIEW".equals(evidence)) {
            if (choice == null) return new B3IncomeClassification("REVIEW", null,
                    "Rendimento de ação sem natureza definida. Consulte o comprovante antes de escolher.");
            if ("DIVIDEND".equals(choice) || "JCP".equals(choice))
                return new B3IncomeClassification("REVIEWED", choice, "Classificação informada após conferência do comprovante.");
        }
        if (choice == null && "STOCK".equals(assetClass) && ("DIVIDEND".equals(evidence) || "JCP".equals(evidence)))
            return new B3IncomeClassification("AUTO", evidence, "Movimentação explícita compatível com ação.");
        if (choice == null && "FII".equals(assetClass) && "REVIEW".equals(evidence))
            return new B3IncomeClassification("AUTO", "FII_INCOME", "Rendimento de fundo imobiliário identificado.");
        return new B3IncomeClassification("INCOMPATIBLE", null, "Movimento ou escolha incompatível com a classe do ativo.");
    }
}
