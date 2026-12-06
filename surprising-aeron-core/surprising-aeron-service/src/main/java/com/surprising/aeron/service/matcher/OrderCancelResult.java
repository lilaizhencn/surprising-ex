package com.surprising.aeron.service.matcher;

import com.surprising.aeron.protocol.CoreGuards;

/** 一项订单撤销操作的撮合结果，账户结算据此决定是否更新订单和释放剩余预留。 */
public record OrderCancelResult(long orderId, boolean accepted) {
    public OrderCancelResult {
        CoreGuards.rejectIf(orderId <= 0, "invalid cancellation result");
    }
}
