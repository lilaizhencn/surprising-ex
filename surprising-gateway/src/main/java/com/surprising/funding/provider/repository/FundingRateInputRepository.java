package com.surprising.funding.provider.repository;

import com.surprising.funding.provider.config.FundingProperties;
import com.surprising.funding.provider.model.FundingProviderModels.FundingRateInput;
import com.surprising.instrument.api.cache.InstrumentSnapshotCache;
import com.surprising.instrument.api.model.InstrumentApiModels.InstrumentStatus;
import com.surprising.price.api.model.PriceApiModels.MarkPriceEvent;
import com.surprising.price.consumer.LatestMarkPriceCache;
import com.surprising.product.api.ProductLine;
import com.surprising.product.api.utils.InstrumentIds;
import com.surprising.trading.api.utils.Guards;
import java.math.*;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

/** 读取资金费率计算所需的当前合约参数（直接使用本地不可变合约快照与内存标记价）。 */
@Repository
public class FundingRateInputRepository {
    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000L);
    private final FundingProperties properties;
    private final LatestMarkPriceCache markPriceCache;
    private final InstrumentSnapshotCache snapshotCache;

    @Autowired
    public FundingRateInputRepository(
            FundingProperties properties,
            LatestMarkPriceCache markPriceCache,
            InstrumentSnapshotCache snapshotCache) {
        this.properties = properties;
        this.markPriceCache = markPriceCache;
        this.snapshotCache = snapshotCache;
    }

    public List<FundingRateInput> find(Duration maxMarkAge) {
        List<MarkPriceEvent> markPrices = markPriceCache.freshSnapshots(maxMarkAge);
        if (markPrices.isEmpty()) return List.of();
        ProductLine productLine = properties.getProductLine();
        Guards.rejectStateIf(
                snapshotCache == null || !snapshotCache.initialized(productLine),
                "资金费率合约 JVM 快照尚未就绪");
        if (!productLine.isFundingProduct()) return List.of();
        List<FundingRateInput> result = new ArrayList<>(markPrices.size());
        for (MarkPriceEvent mark : markPrices) {
            var instrument =
                    snapshotCache
                            .current(
                                    productLine,
                                    InstrumentIds.parse(mark.instrumentId()),
                                    mark.instrumentChangeId())
                            .orElse(null);
            if (instrument == null
                    || instrument.status() != InstrumentStatus.TRADING
                    || instrument.fundingIntervalHours() <= 0
                    || mark.markPrice() == null
                    || mark.indexPrice() == null
                    || mark.indexPrice().signum() <= 0) continue;
            long premium =
                    mark.markPrice()
                            .subtract(mark.indexPrice())
                            .multiply(MILLION)
                            .divide(mark.indexPrice(), 0, RoundingMode.HALF_UP)
                            .longValueExact();
            result.add(
                    new FundingRateInput(
                            mark.instrumentId(),
                            mark.sequence(),
                            premium,
                            instrument.interestRatePpm(),
                            instrument.fundingRateFloorPpm(),
                            instrument.fundingRateCapPpm(),
                            instrument.fundingIntervalHours(),
                            mark.eventTime()));
        }
        return List.copyOf(result);
    }
}
