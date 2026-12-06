package com.surprising.trading.order.service;

import com.surprising.instrument.api.cache.InstrumentSnapshotCache;
import com.surprising.instrument.api.model.InstrumentResponse;
import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.order.config.TradingOrderProperties;
import com.surprising.trading.order.model.OrderDomainModels.InstrumentRule;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;

/** 直接从本地合约 JVM 快照读取下单规则。 */
@Service
public class InstrumentSnapshotRuleLookup {
    private final TradingOrderProperties properties;
    private final InstrumentSnapshotCache snapshotCache;

    public InstrumentSnapshotRuleLookup(
            TradingOrderProperties properties, InstrumentSnapshotCache snapshotCache) {
        this.properties = properties;
        this.snapshotCache = snapshotCache;
    }

    public Optional<InstrumentRule> currentRule(String instrumentId) {
        var productLine = properties.getProductLine();
        Guards.rejectStateIf(!snapshotCache.initialized(productLine), "下单合约 JVM 快照尚未就绪");
        return snapshotCache
                .current(
                        productLine,
                        com.surprising.product.api.utils.InstrumentIds.parse(instrumentId))
                .map(this::toRule);
    }

    private InstrumentRule toRule(InstrumentResponse value) {
        return new InstrumentRule(
                Integer.toString(value.instrumentId()),
                value.changeId(),
                value.status().name(),
                value.instrumentType(),
                value.contractType(),
                value.baseAsset(),
                value.quoteAsset(),
                value.settleAsset(),
                value.supportedOrderTypes() == null
                        ? Set.of()
                        : Set.copyOf(value.supportedOrderTypes()),
                value.supportedTimeInForce() == null
                        ? Set.of()
                        : Set.copyOf(value.supportedTimeInForce()),
                value.marketOrderEnabled(),
                value.postOnlyEnabled(),
                value.reduceOnlyEnabled(),
                value.quantityStepUnits(),
                value.minQuantitySteps(),
                value.maxQuantitySteps(),
                value.minNotionalUnits(),
                value.maxNotionalUnits(),
                value.notionalMultiplierUnits(),
                value.maxLeveragePpm(),
                value.initialMarginRatePpm());
    }
}
