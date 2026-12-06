package com.surprising.instrument.provider.utils;

import com.surprising.instrument.api.model.*;
import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.trading.api.utils.Guards;
import java.util.*;

/** 配置表示格式的纯校验。HTTP入口先检查；内部安装/持久化配置复用时不依赖Controller。 */
public final class InstrumentConfigurationFormats {
    private InstrumentConfigurationFormats() {}

    public static void validate(InstrumentUpsertRequest request) {
        Guards.requireNonNull(request, "instrument configuration is required");
        requireSymbol(request.symbol());
        if (request.instrumentId() != null) requirePositive("instrumentId", request.instrumentId());
        requirePositive("baseAssetId", request.baseAssetId());
        requirePositive("quoteAssetId", request.quoteAssetId());
        requirePositive("settleAssetId", request.settleAssetId());
        requirePositive("contractValueAssetId", request.contractValueAssetId());
        Guards.requireNonNull(request.status(), "status is required");
        requirePrecision("pricePrecision", request.pricePrecision());
        requirePrecision("quantityPrecision", request.quantityPrecision());
        requireChoices(
                "supportedOrderTypes", request.supportedOrderTypes(), Set.of("LIMIT", "MARKET"));
        requireChoices(
                "supportedTimeInForce",
                request.supportedTimeInForce(),
                Set.of("GTC", "IOC", "FOK", "GTX"));
        Guards.requireNonNull(request.instrumentType(), "instrumentType is required");
        Guards.rejectIf(request.contractType() == null, "contractType is required");
        if (request.instrumentType() == InstrumentType.OPTION
                && Guards.hasText(request.underlyingInstrumentId()))
            com.surprising.product.api.utils.InstrumentIds.parse(request.underlyingInstrumentId());
        if (request.indexSources() != null) {
            for (IndexSourceConfig source : request.indexSources()) {
                Guards.requireNonNull(source, "index source must not be null");
                validateSource(source);
            }
        }
    }

    private static void validateSource(IndexSourceConfig source) {
        requireUrl("index source baseUrl", source.baseUrl(), Set.of("https", "http"));
        Guards.rejectIf(
                source.path() == null
                        || !source.path().startsWith("/")
                        || source.path().startsWith("//"),
                "index source path must start with a single slash");
        Guards.rejectIf(
                Guards.isBlank(source.sourceSymbol()) || Guards.isBlank(source.parser()),
                "index source symbol and parser are required");
        Guards.rejectIf(
                Guards.isBlank(source.quoteCurrency())
                        || Guards.isBlank(source.targetQuoteCurrency()),
                "index source quote currencies are required");
        requireParser(source.parser());
        if (!source.quoteCurrency().equalsIgnoreCase(source.targetQuoteCurrency())) {
            requireUrl("conversionBaseUrl", source.conversionBaseUrl(), Set.of("https", "http"));
            if (source.conversionPath() == null
                    || !source.conversionPath().startsWith("/")
                    || source.conversionPath().startsWith("//"))
                throw new IllegalArgumentException("conversionPath must start with a single slash");
            requireParser(source.conversionParser());
        }
        if (source.websocketEnabled()) {
            requireParser(source.websocketParser());
            requireUrl("index source websocketUrl", source.websocketUrl(), Set.of("wss", "ws"));
            Guards.rejectIf(
                    Guards.isBlank(source.websocketParser())
                            || Guards.isBlank(source.websocketSubscribeMessage()),
                    "WebSocket parser and subscription message are required");
            try {
                new tools.jackson.databind.ObjectMapper()
                        .readTree(source.websocketSubscribeMessage());
            } catch (RuntimeException error) {
                throw new IllegalArgumentException(
                        "WebSocket subscription message must be valid JSON");
            }
        }
        Guards.rejectIf(
                source.conversionMode() == null
                        || !Set.of("DISCOUNT", "DISABLE").contains(source.conversionMode()),
                "conversionMode must be DISCOUNT or DISABLE");
        Guards.rejectIf(
                source.conversionOperation() == null
                        || !Set.of("MULTIPLY", "DIVIDE").contains(source.conversionOperation()),
                "conversionOperation must be MULTIPLY or DIVIDE");
        Guards.requireNonBlank(source.source(), "index source name is required");
    }

    private static void requireParser(String parser) {
        Guards.rejectIf(
                parser == null
                        || !Set.of(
                                        "BINANCE_BOOK_TICKER",
                                        "OKX_TICKER",
                                        "OKX_INDEX_TICKER",
                                        "BYBIT_TICKER",
                                        "COINBASE_TICKER",
                                        "KRAKEN_TICKER",
                                        "OPTION_RISK_TICKER")
                                .contains(parser),
                () -> "unsupported index source parser: " + parser);
    }

    private static void requirePrecision(String name, int value) {
        Guards.rejectIf(value < 0 || value > 18, name + " must be in [0,18]");
    }

    private static void requireChoices(String name, List<String> values, Set<String> allowed) {
        if (Guards.isEmpty(values)
                || values.stream().anyMatch(v -> v == null || !allowed.contains(v))
                || new HashSet<>(values).size() != values.size())
            throw new IllegalArgumentException(
                    name + " must contain unique supported values: " + allowed);
    }

    private static void requireUrl(String name, String value, Set<String> schemes) {
        try {
            var uri = java.net.URI.create(value);
            if (!schemes.contains(uri.getScheme())
                    || uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getFragment() != null) throw new IllegalArgumentException();
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException(name + " must be an absolute URL using " + schemes);
        }
    }

    private static void requireSymbol(String symbol) {
        if (symbol == null
                || symbol.endsWith("-SWAP")
                || !symbol.matches("[A-Z0-9][A-Z0-9_-]{1,63}")) {
            throw new IllegalArgumentException("invalid symbol: " + symbol);
        }
    }

    private static void requirePositive(String name, long value) {
        Guards.rejectIf(value <= 0, name + " must be positive");
    }
}
