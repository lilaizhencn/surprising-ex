package com.surprising.aeron.service.core;

import com.surprising.aeron.model.CoreStateModels.CoreLeverageKey;
import com.surprising.aeron.protocol.CoreProtocolModels.CoreMarginMode;

/** 查杠杆时复用的可变探针，模拟正式杠杆键的哈希与字段比较。只在所属执行线程查找，不作为映射中的持久键。 */
public final class LeverageLookup {
    long userId;
    String instrumentId;
    CoreMarginMode marginMode;

    public void set(long userId, String instrumentId, CoreMarginMode marginMode) {
        this.userId = userId;
        this.instrumentId = instrumentId;
        this.marginMode = marginMode;
    }

    public void clear() {
        instrumentId = null;
        marginMode = null;
    }

    @Override
    public int hashCode() {
        int hash =
                31 * Long.hashCode(userId) + (instrumentId == null ? 0 : instrumentId.hashCode());
        return 31 * hash + (marginMode == null ? 0 : marginMode.hashCode());
    }

    @Override
    public boolean equals(Object other) {
        return other
                        instanceof
                        CoreLeverageKey(long id, String storedInstrumentId, CoreMarginMode mode)
                && userId == id
                && (instrumentId != null && instrumentId.equals(storedInstrumentId))
                && marginMode == mode;
    }
}
