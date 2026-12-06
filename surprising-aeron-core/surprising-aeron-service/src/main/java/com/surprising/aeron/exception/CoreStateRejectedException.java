package com.surprising.aeron.exception;

import com.surprising.aeron.protocol.CoreGuards;
import lombok.Getter;
import lombok.experimental.Accessors;

/** 表示当前账户、订单或产品状态不允许执行这条命令。它与撮合状态损坏等需要恢复的致命故障不同。 */
public final class CoreStateRejectedException extends RuntimeException {
    @Accessors(fluent = true, chain = false)
    @Getter
    private final String code;

    public CoreStateRejectedException(String code, String message) {
        super(message);
        CoreGuards.rejectIf(CoreGuards.isBlank(code), "rejection code is required");
        this.code = code;
    }
}
