package com.surprising.trading.order.task;

import com.surprising.trading.order.service.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 订单模块定时任务入口，只负责调用订单服务层。 */
@Component
public class OrderMaintenanceTask {
    private final AlgoOrderService algoOrderService;
    private final CancelAllAfterService cancelAllAfterService;
    private final BracketOrderDispatcher bracketOrderDispatcher;

    public OrderMaintenanceTask(
            AlgoOrderService algoOrderService,
            CancelAllAfterService cancelAllAfterService,
            @Autowired(required = false) BracketOrderDispatcher bracketOrderDispatcher) {
        this.algoOrderService = algoOrderService;
        this.cancelAllAfterService = cancelAllAfterService;
        this.bracketOrderDispatcher = bracketOrderDispatcher;
    }

    @Scheduled(fixedDelayString = "${surprising.trading.order.algo.scan-delay-ms:1000}")
    public void scanAlgoOrders() {
        algoOrderService.scanDueAlgoOrders();
    }

    @Scheduled(fixedDelayString = "${surprising.trading.order.cancel-all-after.scan-delay-ms:1000}")
    public void scanCancelAllTimers() {
        cancelAllAfterService.scanDueTimers();
    }

    @Scheduled(fixedDelayString = "${surprising.trading.order.bracket.scan-delay-ms:1000}")
    public void scanPendingBracketOrders() {
        if (bracketOrderDispatcher != null) {
            bracketOrderDispatcher.reconcilePendingBrackets();
        }
    }
}
