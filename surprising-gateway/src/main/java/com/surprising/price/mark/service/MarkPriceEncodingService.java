package com.surprising.price.mark.service;

import com.surprising.instrument.api.cache.InstrumentSnapshotCache;
import com.surprising.instrument.provider.service.InstrumentService;
import com.surprising.price.mark.config.MarkPriceProperties;
import com.surprising.price.mark.model.MarkPriceModels.MarkPriceEncoding;
import com.surprising.trading.api.utils.Guards;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 读取标记价格定点编码参数。
 *
 * <p>当前版本、合约正文和资产精度统一来自本进程不可变合约快照。
 */
@Service
public class MarkPriceEncodingService {
    private final MarkPriceProperties properties;
    private final InstrumentSnapshotCache snapshotCache;
    private final InstrumentService instrumentService;

    public MarkPriceEncodingService(
            MarkPriceProperties properties, InstrumentSnapshotCache snapshotCache) {
        this(properties, snapshotCache, null);
    }

    @Autowired
    public MarkPriceEncodingService(
            MarkPriceProperties properties,
            InstrumentSnapshotCache snapshotCache,
            @Autowired(required = false) InstrumentService instrumentService) {
        this.properties = properties == null ? new MarkPriceProperties() : properties;
        this.snapshotCache = snapshotCache;
        this.instrumentService = instrumentService;
    }

    public MarkPriceEncoding currentEncoding(String instrumentId) {
        Guards.rejectStateIf(
                snapshotCache == null || !snapshotCache.initialized(properties.getProductLine()),
                "标记价格合约 JVM 快照尚未就绪");
        var instrument =
                snapshotCache
                        .current(
                                properties.getProductLine(),
                                com.surprising.product.api.utils.InstrumentIds.parse(instrumentId))
                        .orElseThrow(() -> notFound(instrumentId));
        return encoding(instrument);
    }

    public MarkPriceEncoding encoding(String instrumentId, long instrumentChangeId) {
        Guards.rejectStateIf(
                snapshotCache == null || !snapshotCache.initialized(properties.getProductLine()),
                "标记价格合约 JVM 快照尚未就绪");
        int parsedId = com.surprising.product.api.utils.InstrumentIds.parse(instrumentId);
        var instrument =
                snapshotCache
                        .current(properties.getProductLine(), parsedId, instrumentChangeId)
                        .orElse(null);
        if (instrument == null) {
            if (instrumentService == null) throw notFound(instrumentId, instrumentChangeId);
            var units =
                    instrumentService.tradeEncoding(
                            properties.getProductLine(), parsedId, instrumentChangeId);
            return new MarkPriceEncoding(
                    instrumentChangeId,
                    units.quoteScaleUnits(),
                    units.priceTickUnits(),
                    units.baseScaleUnits(),
                    units.quantityStepUnits());
        }
        return encoding(instrument);
    }

    private MarkPriceEncoding encoding(
            com.surprising.instrument.api.model.InstrumentResponse instrument) {
        long quoteScaleUnits =
                snapshotCache
                        .scale(properties.getProductLine(), instrument.quoteAsset())
                        .orElseThrow(() ->
                                notFound(
                                        Integer.toString(instrument.instrumentId()),
                                        instrument.changeId()));
        long baseScaleUnits =
                snapshotCache
                        .scale(properties.getProductLine(), instrument.baseAsset())
                        .orElseThrow(() ->
                                notFound(
                                        Integer.toString(instrument.instrumentId()),
                                        instrument.changeId()));
        return new MarkPriceEncoding(
                instrument.changeId(),
                quoteScaleUnits,
                instrument.priceTickUnits(),
                baseScaleUnits,
                instrument.quantityStepUnits(),
                instrument.expiryTime());
    }

    private IllegalStateException notFound(String instrumentId) {
        return new IllegalStateException("mark price encoding not found for " + instrumentId);
    }

    private IllegalStateException notFound(String instrumentId, long instrumentChangeId) {
        return new IllegalStateException(
                "mark price encoding not found for "
                        + instrumentId
                        + " version "
                        + instrumentChangeId);
    }
}
