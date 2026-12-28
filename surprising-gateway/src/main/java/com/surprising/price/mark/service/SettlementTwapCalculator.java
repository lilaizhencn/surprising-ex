package com.surprising.price.mark.service;

import com.surprising.trading.api.utils.Guards;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * 交割与期权到期前指数 TWAP（时间加权算术平均）结算价计算器。
 * 仅采纳落在 {@code [expiryTime - window, expiryTime]} 区间内的有效正价格样本，并按最小样本数与合约精度输出不可变结算价。
 */
public final class SettlementTwapCalculator {
    public static final Duration DEFAULT_WINDOW = Duration.ofMinutes(30);
    public static final int DEFAULT_MIN_SAMPLES = 30;

    private SettlementTwapCalculator() {}

    public record IndexSample(Instant sampleTime, BigDecimal indexPrice) {
        public IndexSample {
            Guards.rejectIf(
                    sampleTime == null || indexPrice == null || indexPrice.signum() <= 0,
                    "invalid TWAP index sample");
        }
    }

    public record TwapSettlementPrice(
            BigDecimal twapPrice,
            long priceUnits,
            long priceTicks,
            int sampleCount,
            Instant windowStart,
            Instant windowEnd) {}

    public static TwapSettlementPrice calculate(
            Instant expiryTime,
            Duration window,
            int minSamples,
            List<IndexSample> samples,
            long quoteScaleUnits,
            long priceTickUnits,
            int priceScale) {
        Guards.rejectIf(
                expiryTime == null
                        || window == null
                        || window.isZero()
                        || window.isNegative()
                        || minSamples <= 0
                        || quoteScaleUnits <= 0
                        || priceTickUnits <= 0
                        || priceScale < 0,
                "invalid TWAP settlement configuration");
        Instant windowStart = expiryTime.minus(window);
        BigDecimal sum = BigDecimal.ZERO;
        int count = 0;
        if (samples != null) {
            for (IndexSample sample : samples) {
                if (sample == null) continue;
                Instant t = sample.sampleTime();
                if (t.isBefore(windowStart) || t.isAfter(expiryTime)) continue;
                sum = sum.add(sample.indexPrice());
                count++;
            }
        }
        int actualCount = count;
        Guards.rejectStateIf(
                actualCount < minSamples,
                () ->
                        "insufficient TWAP settlement samples: required="
                                + minSamples
                                + ", actual="
                                + actualCount);
        BigDecimal twap = sum.divide(BigDecimal.valueOf(count), priceScale, RoundingMode.HALF_UP);
        long rawUnits =
                twap.multiply(BigDecimal.valueOf(quoteScaleUnits))
                        .setScale(0, RoundingMode.HALF_UP)
                        .longValueExact();
        long ticks = Math.floorDiv(Math.addExact(rawUnits, priceTickUnits / 2), priceTickUnits);
        Guards.rejectStateIf(ticks <= 0, "TWAP settlement price is below price tick");
        long alignedUnits = Math.multiplyExact(ticks, priceTickUnits);
        return new TwapSettlementPrice(
                twap, alignedUnits, ticks, count, windowStart, expiryTime);
    }
}
