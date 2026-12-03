package com.surprising.gateway.provider.support;

import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.api.model.TradingApiModels.PublicTradeEvent;
import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 公开成交事件通用校验与定点小数换算工具，供标记价和 K 线映射共享。
 */
public final class PublicTradeDecimals {

    public static final int DISPLAY_SCALE = 18;

    private PublicTradeDecimals() {
    }

    public static void validate(PublicTradeEvent event) {
        if (event == null || Guards.isBlank(event.instrumentId())
                || Guards.isBlank(event.tradeId())
                || event.sequence() < 0
                || event.priceTicks() <= 0 || event.quantitySteps() <= 0
                || event.eventTime() == null) {
            throw new IllegalArgumentException("canonical public trade is invalid");
        }
    }

    public static BigDecimal toDecimal(long steps, long unitSize, long scaleUnits) {
        Guards.rejectIf(unitSize <= 0 || scaleUnits <= 0, "instrument scale values must be positive");
        return BigDecimal.valueOf(steps)
                .multiply(BigDecimal.valueOf(unitSize))
                .divide(BigDecimal.valueOf(scaleUnits), DISPLAY_SCALE, RoundingMode.HALF_UP)
                .stripTrailingZeros();
    }
}
