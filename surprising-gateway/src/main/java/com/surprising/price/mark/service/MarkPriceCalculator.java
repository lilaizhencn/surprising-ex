package com.surprising.price.mark.service;

import com.surprising.price.api.model.PriceApiModels.*;
import com.surprising.price.mark.config.MarkPriceProperties;
import com.surprising.price.mark.model.MarkPriceModels.MarkPriceEncoding;
import com.surprising.trading.api.utils.Guards;
import java.math.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.springframework.stereotype.Service;

@Service
public class MarkPriceCalculator {
    private final MarkPriceProperties properties;

    public MarkPriceCalculator(MarkPriceProperties properties) {
        this.properties = properties;
    }

    public MarkPriceEvent calculate(
            String instrumentId,
            long sequence,
            IndexPriceEvent index,
            PerpBookTickerEvent book,
            PerpTradeEvent trade,
            PerpFundingRateEvent funding,
            BigDecimal basisAverage,
            MarkPriceEncoding encoding,
            Instant now) {
        if (properties.getProductLine() == com.surprising.product.api.ProductLine.OPTION)
            return calculateOption(instrumentId, sequence, index, encoding, now);
        int scale = properties.getCalculation().getScale();
        BigDecimal indexPrice = index.indexPrice();
        boolean deliveryProduct = properties.getProductLine().isDeliveryProduct();
        BigDecimal fundingRate =
                deliveryProduct || funding == null ? BigDecimal.ZERO : funding.fundingRate();
        int intervalHours =
                funding == null || funding.fundingIntervalHours() <= 0
                        ? properties.getCalculation().getDefaultFundingIntervalHours()
                        : funding.fundingIntervalHours();
        Instant nextFundingTime =
                deliveryProduct
                        ? null
                        : funding == null
                                ? nextFundingBoundary(now, intervalHours)
                                : funding.nextFundingTime();
        long timeUntilFundingSeconds =
                nextFundingTime == null
                        ? 0L
                        : Math.max(0, Duration.between(now, nextFundingTime).toSeconds());
        BigDecimal fundingFraction =
                deliveryProduct
                        ? BigDecimal.ZERO
                        : BigDecimal.valueOf(timeUntilFundingSeconds)
                                .divide(
                                        BigDecimal.valueOf(intervalHours * 3600L),
                                        scale,
                                        RoundingMode.HALF_UP);
        // 交割合约无资金费率，天然存在远期升贴水基差：Price1 使用指数价 + 移动平均基差，
        // Price2 使用实时盘口中间价，避免将交割标记价错误拉向现货指数价触发误强平。
        BigDecimal price1 =
                deliveryProduct
                        ? indexPrice.add(basisAverage).setScale(scale, RoundingMode.HALF_UP)
                        : indexPrice
                                .multiply(BigDecimal.ONE.add(fundingRate.multiply(fundingFraction)))
                                .setScale(scale, RoundingMode.HALF_UP);
        BigDecimal price2 =
                book == null
                        ? null
                        : deliveryProduct
                                ? indexPrice
                                        .add(basis(index, book))
                                        .setScale(scale, RoundingMode.HALF_UP)
                                : indexPrice
                                        .add(basisAverage)
                                        .setScale(scale, RoundingMode.HALF_UP);
        BigDecimal lastTradePrice = trade == null ? null : trade.price();
        // 启动/恢复规则：输入不足时交割用基差均价、永续用资金费收敛价，不伪造盘口或成交。
        boolean startingMarket = book == null || trade == null;
        BigDecimal rawMark =
                startingMarket ? price1 : median(List.of(price1, price2, lastTradePrice));
        BigDecimal clampAnchor = deliveryProduct ? price1 : indexPrice;
        BigDecimal clampLow =
                clampAnchor
                        .multiply(
                                BigDecimal.ONE.subtract(
                                        properties.getCalculation().getClampRatio()))
                        .setScale(scale, RoundingMode.HALF_UP);
        BigDecimal clampHigh =
                clampAnchor
                        .multiply(BigDecimal.ONE.add(properties.getCalculation().getClampRatio()))
                        .setScale(scale, RoundingMode.HALF_UP);
        BigDecimal markPrice =
                rawMark.max(clampLow).min(clampHigh).setScale(scale, RoundingMode.HALF_UP);
        PriceStatus status =
                startingMarket
                        ? PriceStatus.DEGRADED
                        : markPrice.compareTo(rawMark) == 0
                                ? PriceStatus.HEALTHY
                                : PriceStatus.CLAMPED;
        if (status == PriceStatus.HEALTHY
                && (funding == null && properties.isFundingRateExpected()
                        || index.status() == PriceStatus.DEGRADED
                        || Duration.between(trade.tradeTime(), now)
                                        .compareTo(properties.getCalculation().getMaxInputAge())
                                > 0)) {
            status = PriceStatus.DEGRADED;
        }
        long markPriceUnits =
                markPrice
                        .multiply(BigDecimal.valueOf(encoding.quoteScaleUnits()))
                        .setScale(0, RoundingMode.HALF_UP)
                        .longValueExact();
        long markPriceTicks =
                Math.floorDiv(
                        Math.addExact(markPriceUnits, encoding.priceTickUnits() / 2),
                        encoding.priceTickUnits());
        return new MarkPriceEvent(
                properties.getProductLine(),
                instrumentId,
                encoding.instrumentChangeId(),
                markPriceUnits,
                markPriceTicks,
                markPrice,
                indexPrice,
                null,
                price1,
                price2,
                lastTradePrice,
                book == null ? null : book.bestBidPrice(),
                book == null ? null : book.bestAskPrice(),
                fundingRate,
                nextFundingTime,
                timeUntilFundingSeconds,
                basisAverage,
                properties.getCalculation().getBasisWindow().toSeconds(),
                clampLow,
                clampHigh,
                sequence,
                status,
                now,
                now);
    }

    private MarkPriceEvent calculateOption(
            String instrumentId,
            long sequence,
            IndexPriceEvent index,
            MarkPriceEncoding encoding,
            Instant now) {
        var reference = index.optionReference();
        Guards.rejectIf(
                reference == null
                        || encoding.expiryTime() == null
                        || encoding.expiryTime().toEpochMilli()
                                != reference.expiryTime().toEpochMilli()
                        || !encoding.expiryTime().isAfter(now),
                "option reference must match the configured contract expiry");
        BigDecimal premium = reference.premiumPrice();
        long units =
                premium.multiply(BigDecimal.valueOf(encoding.quoteScaleUnits()))
                        .setScale(0, RoundingMode.HALF_UP)
                        .longValueExact();
        long ticks =
                Math.floorDiv(
                        Math.addExact(units, encoding.priceTickUnits() / 2),
                        encoding.priceTickUnits());
        Guards.rejectIf(ticks <= 0, "option premium is below its price tick");
        return new MarkPriceEvent(
                properties.getProductLine(),
                instrumentId,
                encoding.instrumentChangeId(),
                units,
                ticks,
                premium,
                index.indexPrice(),
                reference.sameExpiryForwardPrice(),
                premium,
                null,
                null,
                null,
                null,
                BigDecimal.ZERO,
                null,
                0,
                BigDecimal.ZERO,
                0,
                premium,
                premium,
                sequence,
                index.status(),
                now,
                now);
    }

    public BigDecimal basis(IndexPriceEvent index, PerpBookTickerEvent book) {
        BigDecimal mid =
                book.bestBidPrice()
                        .add(book.bestAskPrice())
                        .divide(
                                BigDecimal.valueOf(2),
                                properties.getCalculation().getScale(),
                                RoundingMode.HALF_UP);
        return mid.subtract(index.indexPrice());
    }

    private BigDecimal median(List<BigDecimal> prices) {
        return prices.stream().sorted().skip(1).findFirst().orElseThrow();
    }

    private Instant nextFundingBoundary(Instant now, int intervalHours) {
        long intervalSeconds = Math.multiplyExact(intervalHours, 3600L);
        long epochSeconds = now.truncatedTo(ChronoUnit.SECONDS).getEpochSecond();
        return Instant.ofEpochSecond(((epochSeconds / intervalSeconds) + 1L) * intervalSeconds);
    }
}
