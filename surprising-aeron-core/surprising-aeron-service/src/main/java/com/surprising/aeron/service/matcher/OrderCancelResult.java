package com.surprising.aeron.service.matcher;

/** 一项订单撤销操作的撮合结果，账户结算据此决定是否更新订单和释放剩余预留。 */
public record OrderCancelResult(long orderId, boolean accepted) {
    public OrderCancelResult {
        if (orderId <= 0) throw new IllegalArgumentException("invalid cancellation result");
    }
}
