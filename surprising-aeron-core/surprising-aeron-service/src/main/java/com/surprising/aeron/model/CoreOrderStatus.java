package com.surprising.aeron.model;

/** 普通订单在 Core 中的状态。 */
public enum CoreOrderStatus {
    OPEN,
    CANCELED,
    FILLED,
    REJECTED;

    public boolean terminal() { return this != OPEN; }
}
