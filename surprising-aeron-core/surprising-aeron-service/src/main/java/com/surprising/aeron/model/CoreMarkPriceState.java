package com.surprising.aeron.model;

/** 某个币对一版不可变的行情记录，把标记价、指数价、远期价和最新成交价与行情序号一起保存，供风险判断和条件单扫描使用。 */
public record CoreMarkPriceState(String instrumentId, long markPriceTicks,
                                 long indexPriceTicks, long forwardPriceTicks, long priceSequence,
                                 long generatedAtEpochMillis, long lastPriceTicks) {
    public CoreMarkPriceState(String instrumentId, long markPriceTicks,
                              long indexPriceTicks, long forwardPriceTicks, long priceSequence,
                              long generatedAtEpochMillis) {
        this(instrumentId, markPriceTicks, indexPriceTicks, forwardPriceTicks,
                priceSequence, generatedAtEpochMillis, 0);
    }
    public CoreMarkPriceState {
        instrumentId = InstrumentId.requireValid(instrumentId);
        if (markPriceTicks <= 0 || indexPriceTicks < 0 || forwardPriceTicks < 0 || lastPriceTicks < 0
                || priceSequence <= 0 || generatedAtEpochMillis <= 0) {
            throw new IllegalArgumentException("invalid mark price state");
        }
    }

    public CoreMarkPriceState(String instrumentId, long markPriceTicks, long priceSequence,
                              long generatedAtEpochMillis) {
        this(instrumentId, markPriceTicks, 0, 0, priceSequence, generatedAtEpochMillis);
    }
}
