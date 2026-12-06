package com.surprising.price.mark.model;

import com.surprising.price.api.model.PriceApiModels.*;
import com.surprising.trading.api.utils.Guards;

public final class MarkPriceModels {
    private MarkPriceModels() {}

    /** Audit envelope paired with its original Kafka JSON for lossless diagnostics. */
    public record MarkPriceAuditRecord(MarkPricePublishedEvent event, String payloadJson) {}

    public record MarkPriceEncoding(
            long instrumentChangeId,
            long quoteScaleUnits,
            long priceTickUnits,
            long baseScaleUnits,
            long quantityStepUnits,
            java.time.Instant expiryTime) {
        public MarkPriceEncoding(
                long instrumentChangeId,
                long quoteScaleUnits,
                long priceTickUnits,
                long baseScaleUnits,
                long quantityStepUnits) {
            this(
                    instrumentChangeId,
                    quoteScaleUnits,
                    priceTickUnits,
                    baseScaleUnits,
                    quantityStepUnits,
                    null);
        }

        public MarkPriceEncoding {
            Guards.rejectIf(
                    instrumentChangeId <= 0
                            || quoteScaleUnits <= 0
                            || priceTickUnits <= 0
                            || baseScaleUnits <= 0
                            || quantityStepUnits <= 0,
                    "mark price encoding values must be positive");
        }
    }

    /** 标记价格当前输入事实及可用性，不持有计算状态。 */
    public record MarketInputs(
            IndexPriceEvent index,
            PerpBookTickerEvent book,
            PerpTradeEvent lastTrade,
            boolean indexUsable,
            boolean bookUsable,
            boolean tradeUsable) {}
}
