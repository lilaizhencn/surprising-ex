package com.surprising.aeron.service.settlement;

import com.surprising.aeron.model.CoreStateModels.CoreOrderStatus;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.service.account.AccountPartition;
import com.surprising.aeron.service.core.AccountBook;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.order.*;
import exchange.core2.core.common.MatcherEventType;
import exchange.core2.core.common.MatcherResult.MatcherEvent;
import java.util.List;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.experimental.Accessors;
import org.eclipse.collections.impl.set.mutable.primitive.LongHashSet;

/** 下单步骤 4.2–4.6 的可复用结算事件；ready 还等待发布方交出租约，清理前须交出 changes。 */

/** 下单步骤 4.2：Matcher 根据原生成交事实构建受影响订单和账户 Lane 路由。数组、事件和准入引用受在途槽租约约束，不能当成永久快照。 */
@Accessors(fluent = true, chain = false)
public final class TradeSettlementPlan {
    @Getter(value = AccessLevel.PACKAGE)
    private boolean rejectedTaker;

    public TradeSettlementPlan rejectTaker(boolean rejected) {
        CoreGuards.rejectIf(rejected && tradeCount != 0, "rejected taker cannot contain trades");
        rejectedTaker = rejected;
        return this;
    }

    @Getter private long coreSequence;
    @Getter private long takerOrderId;
    @Getter private long activeUserId;
    @Getter private long requiredLaneMask;
    private long[] orderIds;
    @Getter private int orderCount;
    private List<MatcherEvent> matcherEvents;
    @Getter private int tradeCount;
    private long[] preCancellationOrderIds;
    private int preCancellationSize;
    private long[] preCancellationStorage;
    private int[] makerLaneHeads;
    private int[] makerLaneNext;
    private int takerLaneId = -1;
    private boolean laneEventsIndexed;
    private static final long[] NO_ORDERS = new long[0];

    @Getter(value = AccessLevel.PACKAGE)
    private Order admittedTaker;

    private com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderSide directTakerSide;
    private int directTakerSymbolId;
    private CoreInstrument directTakerInstrument;
    private final LongHashSet directOrderKeys = new LongHashSet();

    public TradeSettlementPlan() {
        orderIds = new long[8];
        preCancellationOrderIds = NO_ORDERS;
        matcherEvents = List.of();
    }

    public void clearReferences() {
        matcherEvents = List.of();
        completedTrigger = null;
        preCancellationOrderIds = NO_ORDERS;
        preCancellationSize = 0;
        rejectedTaker = false;
        laneEventsIndexed = false;
        orderCount = tradeCount = 0;
        admittedTaker = null;
        takerLaneId = -1;
        directTakerSide = null;
        directTakerSymbolId = 0;
        directTakerInstrument = null;
    }

    void buildDirectNative(
            long sequence,
            Order taker,
            CoreInstrument instrument,
            exchange.core2.core.common.MatcherResult result,
            AccountBook accountBook) {
        CoreGuards.rejectIf(
                taker == null
                        || instrument == null
                        || result == null
                        || instrument != taker.instrument(),
                "invalid direct native matcher fact");
        buildDirectNative(
                sequence,
                taker.orderId(),
                taker.userId(),
                taker.side(),
                taker.symbolId(),
                taker.instrument(),
                taker.remainingQuantitySteps(),
                taker,
                result,
                accountBook);
    }

    void buildDirectNative(
            long sequence,
            long userId,
            ResolvedPlaceOrder taker,
            CoreInstrument instrument,
            exchange.core2.core.common.MatcherResult result,
            AccountBook accountBook) {
        CoreGuards.rejectIf(
                userId <= 0
                        || taker == null
                        || instrument == null
                        || result == null
                        || instrument != taker.instrument(),
                "invalid direct native matcher fact");
        buildDirectNative(
                sequence,
                taker.orderId(),
                userId,
                taker.side(),
                taker.symbolId(),
                taker.instrument(),
                taker.quantitySteps(),
                null,
                result,
                accountBook);
    }

    private void buildDirectNative(
            long sequence,
            long orderId,
            long userId,
            com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderSide side,
            int symbolId,
            CoreInstrument takerInstrument,
            long remainingQuantity,
            Order taker,
            exchange.core2.core.common.MatcherResult result,
            AccountBook accountBook) {
        clearReferences();
        coreSequence = sequence;
        admittedTaker = taker;
        directTakerSide = side;
        directTakerSymbolId = symbolId;
        directTakerInstrument = takerInstrument;
        takerOrderId = orderId;
        activeUserId = userId;
        takerLaneId = accountBook.topology().accountLaneId(activeUserId);
        requiredLaneMask = accountBook.topology().accountLaneMask(activeUserId);
        matcherEvents = result.events();
        int eventCount = matcherEvents.size();
        if (eventCount == 0) {
            orderIds[0] = takerOrderId;
            orderCount = 1;
            rejectTaker(!TradeSettlement.nativeAccepted(result));
            return;
        }
        int capacity = Math.addExact(eventCount, 1);
        if (orderIds.length < capacity)
            orderIds = new long[Math.max(capacity, orderIds.length * 2)];
        if (eventCount <= 4) {
            orderIds[0] = takerOrderId;
            int count = 1;
            long remaining = remainingQuantity;
            for (int index = 0; index < eventCount; index++) {
                MatcherEvent event = matcherEvents.get(index);
                CoreGuards.rejectIf(event == null, "missing matcher event");
                if (event.eventType() != MatcherEventType.TRADE) continue;
                CoreGuards.rejectStateIf(
                        event.price() <= 0
                                || event.size() <= 0
                                || event.matchedOrderId() <= 0
                                || event.matchedOrderUid() <= 0
                                || (event.matchedOrderUid() == activeUserId
                                        && !accountBook.selfTradeAllowed(activeUserId)),
                        "invalid direct fill identity or quantity");
                remaining = Math.subtractExact(remaining, event.size());
                CoreGuards.rejectStateIf(remaining < 0, "fill exceeds admitted taker quantity");
                count = addUniqueLinear(orderIds, count, event.matchedOrderId());
                requiredLaneMask |= accountBook.topology().accountLaneMask(event.matchedOrderUid());
                tradeCount++;
            }
            orderCount = count;
            rejectTaker(!TradeSettlement.nativeAccepted(result));
            return;
        }
        LongHashSet keys = directOrderKeys;
        try {
            orderCount = addUnique(keys, orderIds, 0, takerOrderId);
            long remaining = remainingQuantity;
            for (int index = 0; index < eventCount; index++) {
                MatcherEvent event = matcherEvents.get(index);
                CoreGuards.rejectIf(event == null, "missing matcher event");
                if (event.eventType() != MatcherEventType.TRADE) continue;
                CoreGuards.rejectStateIf(
                        event.price() <= 0
                                || event.size() <= 0
                                || event.matchedOrderId() <= 0
                                || event.matchedOrderUid() <= 0
                                || (event.matchedOrderUid() == activeUserId
                                        && !accountBook.selfTradeAllowed(activeUserId)),
                        "invalid direct fill identity or quantity");
                remaining = Math.subtractExact(remaining, event.size());
                CoreGuards.rejectStateIf(remaining < 0, "fill exceeds admitted taker quantity");
                orderCount = addUnique(keys, orderIds, orderCount, event.matchedOrderId());
                requiredLaneMask |= accountBook.topology().accountLaneMask(event.matchedOrderUid());
                tradeCount++;
            }
            rejectTaker(!TradeSettlement.nativeAccepted(result));
            indexLaneEvents(accountBook);
        } finally {
            keys.clear();
        }
    }

    private static int addUniqueLinear(long[] values, int size, long value) {
        for (int i = 0; i < size; i++) {
            if (values[i] == value) return size;
        }
        values[size] = value;
        return size + 1;
    }

    private static int addUnique(LongHashSet unique, long[] values, int size, long value) {
        if (!unique.add(value)) return size;
        values[size] = value;
        return size + 1;
    }

    void buildDirectNativeCancellation(
            long sequence,
            long userId,
            long orderId,
            exchange.core2.core.common.MatcherResult result,
            AccountBook accountBook) {
        CoreGuards.rejectIf(orderId <= 0 || result == null, "invalid direct cancellation fact");
        for (int index = 0; index < result.events().size(); index++) {
            MatcherEvent event = result.events().get(index);
            CoreGuards.rejectStateIf(
                    event == null || event.eventType() == MatcherEventType.TRADE,
                    "cancel result contains a trade");
        }
        clearReferences();
        boolean accepted = TradeSettlement.nativeAccepted(result);
        coreSequence = sequence;
        takerOrderId = orderId;
        activeUserId = userId;
        takerLaneId = accountBook.topology().accountLaneId(activeUserId);
        rejectedTaker = !accepted;
        requiredLaneMask = accountBook.topology().accountLaneMask(activeUserId);
        orderCount = accepted ? 1 : 0;
        if (orderCount != 0) orderIds[0] = orderId;
    }

    void prepareRejectedDirect(long sequence, long userId, long orderId, long laneMask) {
        CoreGuards.rejectIf(
                sequence <= 0 || userId <= 0 || orderId <= 0 || laneMask == 0,
                "invalid rejected direct matcher fact");
        clearReferences();
        coreSequence = sequence;
        takerOrderId = orderId;
        activeUserId = userId;
        requiredLaneMask = laneMask;
        rejectedTaker = true;
        orderCount = tradeCount = 0;
    }

    void omitUnplacedOrder() {
        int count = 0;
        for (int index = 0; index < orderCount; index++)
            if (orderIds[index] != takerOrderId) orderIds[count++] = orderIds[index];
        orderCount = count;
    }

    void validateDirectLane(
            AccountPartition lane,
            AccountBook accountBook,
            IdIndex identities,
            CoreInstrument instrument) {
        if (directTakerSide == null) return;
        if (accountBook.topology().accountLaneId(activeUserId) == lane.laneId()) {
            Order taker = lane.order(takerOrderId);
            requireDirectOrder(taker, activeUserId, directTakerSide);
            if (tradeCount != 0)
                accountBook.retainDirectPositionIdentity(lane, identities, instrument, taker);
        }
        for (int index = firstMatcherEvent(lane.laneId());
                index >= 0;
                index = nextMatcherEvent(index, lane.laneId())) {
            MatcherEvent event = matcherEvents.get(index);
            if (event.eventType() != MatcherEventType.TRADE
                    || !matcherEventTouchesLane(index, lane.laneId(), accountBook)
                    || accountBook.topology().accountLaneId(event.matchedOrderUid())
                            != lane.laneId()) continue;
            Order maker = lane.order(event.matchedOrderId());
            requireDirectOrder(
                    maker,
                    event.matchedOrderUid(),
                    directTakerSide
                                    == com.surprising.aeron.protocol.CoreProtocolModels
                                            .CoreOrderSide.BUY
                            ? com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderSide.SELL
                            : com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderSide.BUY);
            CoreGuards.rejectStateIf(
                    maker.remainingQuantitySteps() < event.size(),
                    "fill exceeds Lane maker remaining quantity");
            accountBook.retainDirectPositionIdentity(lane, identities, instrument, maker);
        }
    }

    private void requireDirectOrder(
            Order order,
            long userId,
            com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderSide side) {
        CoreGuards.rejectStateIf(
                order == null
                        || order.status() != CoreOrderStatus.OPEN
                        || order.userId() != userId
                        || order.symbolId() != directTakerSymbolId
                        || order.side() != side
                        || order.instrument() != directTakerInstrument,
                "matcher fact does not match Lane-owned order");
    }

    @Getter private com.surprising.aeron.model.CoreTriggerOrderState completedTrigger;

    public TradeSettlementPlan completeTrigger(
            com.surprising.aeron.model.CoreTriggerOrderState value) {
        if (value == null
                || value.userId() != activeUserId
                || (rejectedTaker
                        ? value.status()
                                        != com.surprising.aeron.protocol.CoreProtocolModels
                                                .CoreTriggerOrderStatus.TRIGGER_FAILED
                                || value.placedOrderId() != 0
                        : value.placedOrderId() != takerOrderId)
                || completedTrigger != null)
            throw new IllegalArgumentException("invalid settlement trigger completion");
        completedTrigger = value;
        return this;
    }

    public long orderId(int index) {
        return orderIds[index];
    }

    public int matcherEventCount() {
        return matcherEvents.size();
    }

    public MatcherEvent matcherEvent(int index) {
        return matcherEvents.get(index);
    }

    void acceptedReplacementCancellation(long orderId) {
        CoreGuards.rejectIf(orderId <= 0, "replacement cancellation is required");
        ensurePreCancellationCapacity(1);
        preCancellationStorage[0] = orderId;
        preCancellationOrderIds = preCancellationStorage;
        preCancellationSize = 1;
    }

    void acceptedPreCancellations(long[] orderIds, int count) {
        CoreGuards.rejectIf(
                count < 0 || count != 0 && (orderIds == null || count > orderIds.length),
                "accepted cancellations are invalid");
        if (count == 0) return;
        ensurePreCancellationCapacity(preCancellationSize + count);
        System.arraycopy(orderIds, 0, preCancellationStorage, preCancellationSize, count);
        preCancellationSize += count;
        preCancellationOrderIds = preCancellationStorage;
    }

    private void ensurePreCancellationCapacity(int required) {
        if (required <= 0) return;
        if (preCancellationStorage == null) {
            preCancellationStorage = new long[Math.max(4, required)];
        } else if (preCancellationStorage.length < required) {
            preCancellationStorage =
                    java.util.Arrays.copyOf(
                            preCancellationStorage,
                            Math.max(required, preCancellationStorage.length * 2));
        }
    }

    public int preCancellationCount() {
        return preCancellationSize;
    }

    long preCancellationOrderId(int index) {
        return preCancellationOrderIds[index];
    }

    private TradeSettlementPlan indexLaneEvents(AccountBook accountBook) {
        // 深度成交时各 maker Lane 只沿自己的事件链读取， taker Lane 仍保留原事件顺序，不复制成交事件。
        if (matcherEvents.size() < 8 || Long.bitCount(requiredLaneMask) < 2) return this;
        laneEventsIndexed = true;
        if (makerLaneHeads == null
                || makerLaneHeads.length != accountBook.topology().accountLaneCount())
            makerLaneHeads = new int[accountBook.topology().accountLaneCount()];
        if (makerLaneNext == null || makerLaneNext.length < matcherEvents.size())
            makerLaneNext = new int[matcherEvents.size()];
        java.util.Arrays.fill(makerLaneHeads, -1);
        for (int index = matcherEvents.size() - 1; index >= 0; index--) {
            MatcherEvent event = matcherEvents.get(index);
            if (event.eventType() != MatcherEventType.TRADE) continue;
            int lane = accountBook.topology().accountLaneId(event.matchedOrderUid());
            makerLaneNext[index] = makerLaneHeads[lane];
            makerLaneHeads[lane] = index;
        }
        return this;
    }

    int firstMatcherEvent(int laneId) {
        if (laneEventsIndexed && laneId != takerLaneId) return makerLaneHeads[laneId];
        return matcherEvents.isEmpty() ? -1 : 0;
    }

    int nextMatcherEvent(int index, int laneId) {
        if (laneEventsIndexed && laneId != takerLaneId) return makerLaneNext[index];
        return index + 1 < matcherEvents.size() ? index + 1 : -1;
    }

    public boolean matcherEventTouchesLane(int index, int laneId, AccountBook accountBook) {
        if (laneEventsIndexed && laneId != takerLaneId) return true;
        MatcherEvent event = matcherEvents.get(index);
        return takerLaneId == laneId
                || accountBook.topology().accountLaneId(event.matchedOrderUid()) == laneId;
    }
}
