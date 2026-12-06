package com.surprising.aeron.service.order;

import com.surprising.aeron.protocol.CoreGuards;
import java.util.List;

/** 单笔下单与改单准入事件共用的 Lane 结果：完成位为 volatile，Owner 读到完成后才读取拒绝和平仓容量撤单。 */
abstract class OrderCheckEvent extends ResolvedPlaceOrder {
    long openInterestSteps;
    RuntimeException rejection;
    List<Long> closeCapacityCancellations = List.of();
    boolean completed;

    public void bindOpenInterest(long openInterestSteps) {
        this.openInterestSteps = openInterestSteps;
    }

    public long openInterestSteps() {
        return openInterestSteps;
    }

    public boolean complete() {
        return completed;
    }

    public RuntimeException rejection() {
        CoreGuards.rejectStateIf(!completed, "admission is incomplete");
        return rejection;
    }

    public List<Long> closeCapacityCancellations() {
        CoreGuards.rejectStateIf(!completed, "admission is incomplete");
        return rejection == null ? closeCapacityCancellations : List.of();
    }

    void clearBaseOrderCheck() {
        clearResolvedOrder();
        openInterestSteps = 0;
        rejection = null;
        closeCapacityCancellations = List.of();
        completed = false;
    }
}
