package com.surprising.realtime.provider.option.service;

import com.surprising.candlestick.provider.config.CandlestickProperties;
import com.surprising.instrument.api.cache.InstrumentSnapshotCache;
import com.surprising.instrument.api.model.*;
import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.price.api.model.*;
import com.surprising.price.api.model.PriceApiModels.*;
import com.surprising.product.api.*;
import com.surprising.product.api.utils.InstrumentIds;
import com.surprising.realtime.provider.option.exception.OptionQuoteException;
import com.surprising.realtime.provider.option.model.OptionQuote;
import com.surprising.realtime.provider.option.utils.Black76Reference;
import com.surprising.trading.api.utils.Guards;
import java.math.BigDecimal;
import java.time.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/** realtime 拥有可重建的期权价格读视图；不查询在线 Core、不写账户、不保存派生 Greeks。 */
@Service
@ConditionalOnProperty(name = "surprising.candlestick.kafka.product-line", havingValue = "OPTION")
public final class OptionQuoteService {
    private static final Duration MAX_AGE = Duration.ofSeconds(5);
    private final InstrumentSnapshotCache instruments;
    private final Clock clock;
    // 每合约仅保留一个不可变源事件；Kafka 写、HTTP 读，过期/结束条目由 prune 清除。
    private final ConcurrentHashMap<String, MarkPricePublishedEvent> latest =
            new ConcurrentHashMap<>();

    @Autowired
    public OptionQuoteService(
            InstrumentSnapshotCache instruments, CandlestickProperties properties) {
        this(instruments, Clock.systemUTC());
        Guards.rejectIf(
                properties.getProductLine() != ProductLine.OPTION,
                "option market view requires OPTION product");
    }

    public OptionQuoteService(InstrumentSnapshotCache instruments, Clock clock) {
        this.instruments = instruments;
        this.clock = clock;
    }

    @EventListener
    public void onPrice(PricePublishedEvent publication) {
        if (publication == null
                || publication.eventType() != PriceEventType.MARK_PRICE
                || publication.markPrice() == null
                || publication.markPrice().result() == null) {
            return;
        }
        var mark = publication.markPrice();
        accept(InstrumentIds.parse(mark.result().instrumentId()), mark);
    }

    public void accept(int instrumentId, MarkPricePublishedEvent publication) {
        var mark = publication.result();
        Guards.rejectIf(
                mark.productLine() != ProductLine.OPTION
                        || mark.sequence() <= 0
                        || mark.instrumentChangeId() <= 0
                        || !Integer.toString(instrumentId).equals(mark.instrumentId()),
                "option price identity mismatch");
        var instrument = instruments.current(ProductLine.OPTION, instrumentId).orElse(null);
        if (!active(instrument, clock.instant())) return;
        latest.compute(
                mark.instrumentId(),
                (id, previous) ->
                        previous == null
                                        || mark.instrumentChangeId()
                                                > previous.result().instrumentChangeId()
                                        || mark.instrumentChangeId()
                                                        == previous.result().instrumentChangeId()
                                                && mark.sequence() > previous.result().sequence()
                                ? publication
                                : previous);
    }

    public OptionQuote quote(int id) {
        String instrumentId = Integer.toString(id);
        if (!instruments.initialized(ProductLine.OPTION)) throw unavailable();
        var instrument =
                instruments
                        .current(ProductLine.OPTION, id)
                        .orElseThrow(() -> OptionQuoteException.notFound());
        var now = clock.instant();
        if (!active(instrument, now)) throw unavailable();
        var publication = latest.get(instrumentId);
        if (publication == null) throw unavailable();
        var mark = publication.result();
        var index = publication.indexInput();
        var reference = index == null ? null : index.optionReference();
        if (mark.instrumentChangeId() != instrument.changeId()
                || !usable(mark.status())
                || !fresh(mark.eventTime(), now)
                || !fresh(mark.publishedAt(), now)
                || mark.publishedAt().isBefore(mark.eventTime())
                || index == null
                || !instrumentId.equals(index.instrumentId())
                || !usable(index.status())
                || !positive(index.indexPrice())
                || !fresh(index.eventTime(), now)
                || reference == null
                || reference.expiryTime().toEpochMilli() != instrument.expiryTime().toEpochMilli()
                || !positive(mark.markPrice())
                || !positive(mark.indexPrice())
                || !positive(mark.sameExpiryForwardPrice())
                || mark.markPrice().compareTo(reference.premiumPrice()) != 0
                || mark.indexPrice().compareTo(index.indexPrice()) != 0
                || mark.sameExpiryForwardPrice().compareTo(reference.sameExpiryForwardPrice()) != 0)
            throw unavailable();
        Long scale = instruments.scale(ProductLine.OPTION, instrument.quoteAsset()).orElse(null);
        boolean inverseOption =
                instrument.settleAssetId() == instrument.baseAssetId()
                        && instrument.settleAssetId() != instrument.quoteAssetId();
        boolean linearOption = instrument.settleAssetId() == instrument.quoteAssetId();
        if (scale == null
                || !isPowerOfTen(scale)
                || instrument.strikePriceUnits() == null
                || instrument.strikePriceUnits() <= 0
                || (!linearOption && !inverseOption)
                || instrument.optionExerciseStyle() != OptionExerciseStyle.EUROPEAN
                || instrument.settlementMethod() != ContractSettlementMethod.CASH)
            throw unavailable();
        if (instrument.priceTickUnits() <= 0
                || mark.markPriceUnits() <= 0
                || mark.markPriceTicks() <= 0) throw unavailable();
        long units;
        long ticks;
        try {
            units =
                    mark.markPrice()
                            .multiply(BigDecimal.valueOf(scale))
                            .setScale(0, java.math.RoundingMode.HALF_UP)
                            .longValueExact();
            ticks =
                    Math.floorDiv(
                            Math.addExact(units, instrument.priceTickUnits() / 2),
                            instrument.priceTickUnits());
        } catch (ArithmeticException invalid) {
            throw unavailable();
        }
        if (units != mark.markPriceUnits() || ticks != mark.markPriceTicks()) throw unavailable();
        var strike =
                BigDecimal.valueOf(instrument.strikePriceUnits()).divide(BigDecimal.valueOf(scale));
        double years =
                Duration.between(now, instrument.expiryTime()).toMillis() / (365.0 * 86400 * 1000);
        double forwardVal = mark.sameExpiryForwardPrice().doubleValue();
        double markVal = mark.markPrice().doubleValue();
        double usdPremium = inverseOption ? markVal * forwardVal : markVal;
        var rawGreeks =
                Black76Reference.infer(
                        instrument.optionType() == OptionType.CALL,
                        forwardVal,
                        strike.doubleValue(),
                        usdPremium,
                        years);
        // 币本位期权 Delta 需扣除权利金本身（coinDelta = linearDelta - coinPremium），Vega/Theta 折算为币本位
        var greeks =
                inverseOption && rawGreeks != null && forwardVal > 0.0
                        ? new Black76Reference.Greeks(
                                rawGreeks.impliedVolatility(),
                                rawGreeks.forwardDelta() - markVal,
                                rawGreeks.forwardGamma(),
                                rawGreeks.vegaPerVolPoint() / forwardVal,
                                rawGreeks.thetaPerDay() / forwardVal)
                        : rawGreeks;
        var usdIntrinsic =
                instrument.optionType() == OptionType.CALL
                        ? mark.indexPrice().subtract(strike).max(BigDecimal.ZERO)
                        : strike.subtract(mark.indexPrice()).max(BigDecimal.ZERO);
        var intrinsic =
                inverseOption && mark.indexPrice().signum() > 0
                        ? usdIntrinsic.divide(mark.indexPrice(), 10, java.math.RoundingMode.DOWN)
                        : usdIntrinsic;
        Instant validUntil = mark.eventTime().plus(MAX_AGE);
        if (index.eventTime().plus(MAX_AGE).isBefore(validUntil))
            validUntil = index.eventTime().plus(MAX_AGE);
        if (instrument.expiryTime().isBefore(validUntil)) validUntil = instrument.expiryTime();
        return new OptionQuote(
                "OPTION",
                instrumentId,
                instrument.underlyingInstrumentId(),
                instrument.underlyingProductLine(),
                instrument.optionType(),
                instrument.expiryTime(),
                Long.toString(instrument.strikePriceUnits()),
                strike,
                instrument.baseAsset(),
                instrument.quoteAsset(),
                mark.markPrice(),
                mark.indexPrice(),
                mark.sameExpiryForwardPrice(),
                intrinsic,
                mark.eventTime(),
                validUntil,
                Long.toString(mark.sequence()),
                "BLACK_76_ZERO_RATE_ACT_365",
                BigDecimal.ONE,
                "PER_UNDERLYING_UNIT",
                greeks);
    }

    public void prune() {
        var now = clock.instant();
        latest.forEach((id, value) -> {
            var instrument =
                    instruments.current(ProductLine.OPTION, InstrumentIds.parse(id)).orElse(null);
            if (!active(instrument, now)
                    || !fresh(value.result().eventTime(), now)
                    || instrument.changeId() > value.result().instrumentChangeId())
                latest.remove(id, value);
        });
    }

    private static boolean active(InstrumentResponse instrument, Instant now) {
        return instrument != null
                && instrument.contractType() == ContractType.VANILLA_OPTION
                && instrument.status() != null
                && java.util.Set.of(
                                InstrumentStatus.PRE_TRADING,
                                InstrumentStatus.TRADING,
                                InstrumentStatus.HALT,
                                InstrumentStatus.SETTLING)
                        .contains(instrument.status())
                && instrument.expiryTime() != null
                && instrument.expiryTime().isAfter(now)
                && instrument.optionType() != null;
    }

    private static boolean fresh(Instant time, Instant now) {
        return time != null && !time.isAfter(now) && time.isAfter(now.minus(MAX_AGE));
    }

    private static boolean usable(PriceStatus status) {
        return status != null
                && status != PriceStatus.STALE
                && status != PriceStatus.INSUFFICIENT_SOURCES;
    }

    private static boolean positive(BigDecimal value) {
        return value != null && value.signum() > 0;
    }

    private static boolean isPowerOfTen(long scale) {
        if (scale <= 0) return false;
        long value = scale;
        while (value > 1) {
            if (value % 10 != 0) return false;
            value /= 10;
        }
        return true;
    }

    private static OptionQuoteException unavailable() {
        return OptionQuoteException.unavailable();
    }
}
