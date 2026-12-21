package com.surprising.aeron.service.order;

import com.surprising.aeron.protocol.CoreProtocolModels.ResponseStatus;
import com.surprising.aeron.protocol.CoreResultCode;
import com.surprising.aeron.service.matcher.MatcherResult;
import com.surprising.aeron.service.matcher.MatcherResult.MatcherEvent;
import exchange.core2.core.common.MatcherEventType;
import java.util.List;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.experimental.Accessors;

@Accessors(fluent = true, chain = false)
final class OrderBatchItem {
    @Getter(value = AccessLevel.PACKAGE)
    long orderId;

    @Getter(value = AccessLevel.PACKAGE)
    long originalOrderId;

    @Getter(value = AccessLevel.PACKAGE)
    long replacementOrderId;

    Object command;
    ResponseStatus status;
    CoreResultCode resultCode;
    List<MatcherEvent> executionEvents = List.of();
    private MatcherResult executionSlot;
    private com.surprising.aeron.service.order.Order orderCheckCopy;
    private com.surprising.aeron.service.order.Order resultCopy;

    void captureAdmittedOrder(com.surprising.aeron.service.order.Order order) {
        admittedOrder =
                order == null ? null : (orderCheckCopy = order.copyIntoCommandSlot(orderCheckCopy));
    }

    void captureResultOrder(com.surprising.aeron.service.order.Order order) {
        resultOrder = order == null ? null : (resultCopy = order.copyIntoCommandSlot(resultCopy));
    }

    int captureExecutions(List<MatcherEvent> events) {
        if (events.isEmpty()) {
            executionEvents = List.of();
            return 0;
        }
        if (executionSlot == null) executionSlot = MatcherResult.commandSlot();
        executionSlot.captureEvents(events);
        executionEvents = executionSlot.events();
        int trades = 0;
        for (int index = 0; index < executionEvents.size(); index++) {
            if (executionEvents.get(index).eventType() == MatcherEventType.TRADE) trades++;
        }
        return trades;
    }

    int executionCount;
    long executionTakerUserId;
    com.surprising.aeron.service.order.Order resultOrder;
    String resultOrderSymbol;
    boolean laneResultPrepared;
    com.surprising.aeron.service.order.Order realtimeTakerOrder;
    com.surprising.aeron.service.order.Order admittedOrder;
    String cancelSymbol;

    OrderBatchItem(long orderId, long originalOrderId, long replacementOrderId, Object command) {
        initialize(orderId, originalOrderId, replacementOrderId, command);
    }

    void initialize(long orderId, long originalOrderId, long replacementOrderId, Object command) {
        this.orderId = orderId;
        this.originalOrderId = originalOrderId;
        this.replacementOrderId = replacementOrderId;
        this.command = command;
    }

    void clear() {
        orderId = originalOrderId = replacementOrderId = 0;
        command = null;
        status = null;
        resultCode = null;
        executionEvents = List.of();
        if (executionSlot != null) executionSlot.clearCommandSlot();
        executionCount = 0;
        executionTakerUserId = 0;
        resultOrder = null;
        resultOrderSymbol = null;
        laneResultPrepared = false;
        realtimeTakerOrder = null;
        admittedOrder = null;
        if (orderCheckCopy != null) orderCheckCopy.clearCommandSlot();
        if (resultCopy != null) resultCopy.clearCommandSlot();
        cancelSymbol = null;
    }
}
