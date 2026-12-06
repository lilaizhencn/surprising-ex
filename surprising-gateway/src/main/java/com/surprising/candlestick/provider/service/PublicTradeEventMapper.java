package com.surprising.candlestick.provider.service;

import com.surprising.candlestick.api.model.CandlestickApiModels.*;
import com.surprising.candlestick.provider.aggregation.CandleKey;
import com.surprising.candlestick.provider.config.CandlestickProperties;
import com.surprising.gateway.provider.support.PublicTradeDecimals;
import com.surprising.instrument.api.cache.InstrumentSnapshotCache;
import com.surprising.trading.api.model.TradingApiModels.PublicTradeEvent;
import com.surprising.trading.api.utils.Guards;
import java.math.*;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;

/** 将撮合公开成交事件转换为 K 线聚合事件，并在服务层组合品种与资产精度。 */
@Service("candlestickPublicTradeEventMapper")
public class PublicTradeEventMapper {
    private final InstrumentSnapshotCache snapshotCache;
    private final com.surprising.product.api.ProductLine productLine;
    private final Map<String, InstrumentScale> scales = new ConcurrentHashMap<>();

    public PublicTradeEventMapper(InstrumentSnapshotCache snapshotCache) {
        this(snapshotCache, com.surprising.product.api.ProductLine.LINEAR_PERPETUAL);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PublicTradeEventMapper(
            InstrumentSnapshotCache snapshotCache, CandlestickProperties properties) {
        this(
                snapshotCache,
                properties == null || properties.getKafka() == null
                        ? com.surprising.product.api.ProductLine.LINEAR_PERPETUAL
                        : properties.getProductLine());
    }

    private PublicTradeEventMapper(
            InstrumentSnapshotCache snapshotCache,
            com.surprising.product.api.ProductLine productLine) {
        this.snapshotCache = snapshotCache;
        this.productLine =
                productLine == null
                        ? com.surprising.product.api.ProductLine.LINEAR_PERPETUAL
                        : productLine;
    }

    public TradeEvent toTradeEvent(PublicTradeEvent publicTrade) {
        PublicTradeDecimals.validate(publicTrade);
        String instrumentId = CandleKey.normalizeSymbol(publicTrade.instrumentId());
        InstrumentScale scale = scales.computeIfAbsent(instrumentId, this::loadScale);
        BigDecimal price =
                PublicTradeDecimals.toDecimal(
                        publicTrade.priceTicks(), scale.priceTickUnits(), scale.quoteScaleUnits());
        BigDecimal quantity;
        if (productLine == com.surprising.product.api.ProductLine.LINEAR_PERPETUAL
                || productLine == com.surprising.product.api.ProductLine.LINEAR_DELIVERY) {
            quantity =
                    PublicTradeDecimals.toDecimal(
                            publicTrade.quantitySteps(), scale.contractMultiplierPpm(), 1_000_000L);
        } else if (productLine == com.surprising.product.api.ProductLine.INVERSE_PERPETUAL
                || productLine == com.surprising.product.api.ProductLine.INVERSE_DELIVERY) {
            Guards.rejectIf(
                    scale.notionalMultiplierUnits() <= 0,
                    "inverse contract quote face must be positive");
            // Quote face / actual quote price gives executed base volume. Quote asset
            // scale cancels; quantityStepUnits is not the inverse contract face.
            quantity =
                    BigDecimal.valueOf(publicTrade.quantitySteps())
                            .multiply(BigDecimal.valueOf(scale.notionalMultiplierUnits()))
                            .divide(
                                    BigDecimal.valueOf(publicTrade.priceTicks())
                                            .multiply(BigDecimal.valueOf(scale.priceTickUnits())),
                                    PublicTradeDecimals.DISPLAY_SCALE,
                                    RoundingMode.HALF_UP)
                            .stripTrailingZeros();
        } else if (scale.quantityStepUnits() > 0) {
            quantity =
                    PublicTradeDecimals.toDecimal(
                            publicTrade.quantitySteps(),
                            scale.quantityStepUnits(),
                            scale.baseScaleUnits());
        } else {
            quantity =
                    PublicTradeDecimals.toDecimal(
                            publicTrade.quantitySteps(), scale.contractMultiplierPpm(), 1_000_000L);
        }
        return new TradeEvent(
                instrumentId,
                publicTrade.tradeId(),
                publicTrade.sequence(),
                publicTrade.eventTime(),
                price,
                quantity,
                side(Guards.enumName(publicTrade.takerSide())),
                null,
                null);
    }

    private InstrumentScale loadScale(String instrumentId) {
        Guards.rejectStateIf(
                snapshotCache == null || !snapshotCache.initialized(productLine),
                "K 线合约 JVM 快照尚未就绪");
        var instrument =
                snapshotCache
                        .current(
                                productLine,
                                com.surprising.product.api.utils.InstrumentIds.parse(instrumentId))
                        .orElseThrow(() ->
                                new IllegalArgumentException(
                                        "committed trade encoding unavailable: " + instrumentId));
        long baseScaleUnits =
                snapshotCache
                        .scale(productLine, instrument.baseAsset())
                        .orElseThrow(() ->
                                new IllegalArgumentException(
                                        "asset scale not found for " + instrument.baseAsset()));
        long quoteScaleUnits =
                snapshotCache
                        .scale(productLine, instrument.quoteAsset())
                        .orElseThrow(() ->
                                new IllegalArgumentException(
                                        "asset scale not found for " + instrument.quoteAsset()));
        return new InstrumentScale(
                instrument.priceTickUnits(),
                instrument.quantityStepUnits(),
                instrument.contractMultiplierPpm(),
                instrument.notionalMultiplierUnits(),
                baseScaleUnits,
                quoteScaleUnits);
    }

    private TradeSide side(String takerSide) {
        if (Guards.isBlank(takerSide)) {
            return TradeSide.UNKNOWN;
        }
        try {
            return TradeSide.valueOf(takerSide.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            return TradeSide.UNKNOWN;
        }
    }

    private record InstrumentScale(
            long priceTickUnits,
            long quantityStepUnits,
            long contractMultiplierPpm,
            long notionalMultiplierUnits,
            long baseScaleUnits,
            long quoteScaleUnits) {}
}
