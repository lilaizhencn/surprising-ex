package com.surprising.aeron.service.result;

import com.surprising.aeron.service.order.*;

import com.surprising.aeron.protocol.CoreCommandResultCodec;
import com.surprising.aeron.protocol.CoreFundingProgressCodec;
import com.surprising.aeron.protocol.CoreFundingProgressView;
import com.surprising.aeron.protocol.CoreLiquidationBatchResultCodec;
import com.surprising.aeron.protocol.CoreLiquidationBatchResultView;
import com.surprising.aeron.protocol.CoreLiquidationProgressCodec;
import com.surprising.aeron.protocol.CoreLiquidationProgressView;
import com.surprising.aeron.protocol.CoreOrderStateSource;
import com.surprising.aeron.protocol.CoreRiskScanControlCodec;
import com.surprising.aeron.protocol.CoreRiskScanControlView;
import com.surprising.aeron.protocol.CoreSettlementProgressCodec;
import com.surprising.aeron.protocol.CoreSettlementProgressView;
import com.surprising.aeron.service.core.TradingCore;
import com.surprising.aeron.service.matcher.OrderBookEngine.CancellationOrder;
import com.surprising.aeron.service.matcher.OrderMatchingResult;
import com.surprising.aeron.service.order.OrderCommand;
import com.surprising.aeron.service.order.ReplaceOrderCheck;
import com.surprising.aeron.service.order.Order;
import com.surprising.aeron.support.collection.PrimitiveLongChangeSet;
import com.surprising.aeron.support.collection.PrimitiveLongView;
import java.util.AbstractList;
import java.util.List;
import java.util.RandomAccess;
import lombok.Getter;
import lombok.Setter;
import lombok.experimental.Accessors;
import static com.surprising.aeron.service.core.TradingCore.*;

/** 交易步骤 5–6：Owner 串行复用的当前命令结果工作区，收集变更 ID、借用可编码订单源，并在提交边界选择响应内容。响应数组可能来自共享池，移交后不能由下一命令提前归还。 */
@Accessors(fluent = true, chain = false)
public final class CommandResultBuilder {
    private static final byte[] EMPTY_RESULT = TradingCore.EMPTY_RESPONSE_DATA;
    final TradingCore owner;
    private final ResponseSlotPool responseSlotPool;
    private byte[] responseStorage = EMPTY_RESULT;
    private int responseOffset;
    private int responseLength;

    public CommandResultBuilder(TradingCore owner) {
        this.owner = owner;
        this.responseSlotPool = owner == null ? new ResponseSlotPool(1, ResponseSlotPool.DEFAULT_SLOT_BYTES)
                : owner.responseSlotPool();
    }

    private Order commandSingleOrder;
    private final OrderSource commandSingleOrderSource = new OrderSource();
    private final OrderSourceList commandOrderSources = new OrderSourceList(2);

    public void clearOrderViews() { commandSingleOrder = null; commandOrderSources.clear(); }

    public void beginCommand() {
        discardResponseStorage();
        clearOrderViews();
        commandChangedUserIds = List.of();
        commandChangedOrderIds = List.of();
        commandTradeCount = 0;
        commandFundingProgress = null;
        commandLiquidationProgress = null;
        commandLiquidationBatchResult = null;
        commandSettlementProgress = null;
        commandRiskScanControl = null;
        commandTriggerOrderViews = null;
        resetChangeAccumulators();
    }

    public List<Long> commandChangedUserIds;

    public List<Long> commandChangedOrderIds;

    @Getter @Setter
    PrimitiveLongChangeSet changedUserIds = new PrimitiveLongChangeSet();

    @Getter @Setter
    PrimitiveLongChangeSet changedOrderIds = new PrimitiveLongChangeSet();
    private boolean laneCommitIdsSeeded;

    private final MutableLongListView directChangedUsers = new MutableLongListView();
    private final MutableLongListView directChangedOrders = new MutableLongListView();

    @Getter @Setter
    long commandTradeCount;

    public CoreFundingProgressView commandFundingProgress;

    public CoreLiquidationProgressView commandLiquidationProgress;

    public CoreLiquidationBatchResultView commandLiquidationBatchResult;

    public CoreSettlementProgressView commandSettlementProgress;

    public CoreRiskScanControlView commandRiskScanControl;

    public java.util.List<com.surprising.aeron.protocol.CoreTriggerOrderStateView> commandTriggerOrderViews;

    public void markUserChanged(long userId) { owner.seedChangeAccumulators(); changedUserIds.add(userId); }

    public void markOrderChanged(long orderId) { owner.seedChangeAccumulators(); changedOrderIds.add(orderId); }

    public void setSingleChangedUser(long userId) {
        owner.seedChangeAccumulators();
        changedUserIds.add(userId);
        commandChangedUserIds = List.of();
    }

    public void setSingleChangedOrder(long orderId) {
        owner.seedChangeAccumulators();
        changedOrderIds.add(orderId);
        commandChangedOrderIds = List.of();
    }

    public void beginChangedUsers() { owner.seedChangeAccumulators(); commandChangedUserIds = List.of(); }

    public void addChangedUser(long userId) { changedUserIds.add(userId); }

    public void addLifecycleChanges(Iterable<CancellationOrder> orders) {
        owner.seedChangeAccumulators();
        commandChangedOrderIds = List.of();
        commandChangedUserIds = List.of();
        for (CancellationOrder order : orders) {
            changedOrderIds.add(order.orderId());
            changedUserIds.add(order.userId());
        }
    }

    public void addChangedUsersFromFundingPayments(
            Iterable<? extends com.surprising.aeron.protocol.CoreFundingPaymentView> payments) {
        owner.seedChangeAccumulators();
        commandChangedUserIds = List.of();
        if (payments == null) return;
        for (var payment : payments) if (payment != null) changedUserIds.add(payment.userId());
    }

    public void resetChangeAccumulators() {
        changedUserIds.clear();
        changedOrderIds.clear();
        laneCommitIdsSeeded = false;
    }

    public void markLaneCommitIdsSeeded() { laneCommitIdsSeeded = true; }

    public void materializeChangeAccumulators() {
        owner.seedChangeAccumulators();
        // Lane 结算若已交出当前命令的准确用户键，就不再重复收集 Owner 的整体变化索引。
        // 否则提交挂起期间可能把较早命令的用户混入当前结果。
        if (!laneCommitIdsSeeded) owner.accountBook().acceptChangedUserIds(changedUserIds::add);
        directChangedUsers.bind(changedUserIds);
        directChangedOrders.bind(changedOrderIds);
        commandChangedUserIds = directChangedUsers;
        commandChangedOrderIds = directChangedOrders;
    }

    public void materializeDirectChangeAccumulators() {
        owner.seedChangeAccumulators();
        owner.accountBook().acceptChangedUserIds(changedUserIds::add);
        directChangedUsers.bind(changedUserIds);
        directChangedOrders.bind(changedOrderIds);
        commandChangedUserIds = directChangedUsers;
        commandChangedOrderIds = directChangedOrders;
    }

    public void materializeCommandOrderViews(OrderCommand pending) {
        if (pending.laneResultPrepared()) {
            clearOrderViews();
            return;
        }
        switch (pending.operation()) {
            case PLACE -> {
                materializeResponseOrder(pending, pending.decodedCommand().placeOrder().orderId());
                return;
            }
            case CANCEL -> {
                materializeResponseOrder(pending, pending.decodedCommand().cancelOrder().orderId());
                return;
            }
            case REPLACE, AMEND -> {
                ReplaceOrderCheck orderCheck = owner.requireMatchingOrderCheck(pending);
                materializeResponseOrders(pending, orderCheck.originalOrderId(), orderCheck.command().orderId());
                return;
            }
            case TRIGGER -> {
                materializeResponseOrder(pending, pending.settlementPlan().takerOrderId());
                return;
            }
            default -> { }
        }
        commandSingleOrder = null;
        commandOrderSources.clear();
        for (int index = 0; index < commandChangedOrderIds.size(); index++) {
            long orderId = primitiveOrderId(commandChangedOrderIds, index);
            Order order = owner.runtimeOrder(orderId);
            if (order != null) commandOrderSources.add(order, owner.identities().instrumentId(order.symbolId()));
        }
    }

    private static long primitiveOrderId(List<Long> orderIds, int index) {
        if (orderIds instanceof PrimitiveLongView primitive) return primitive.primitiveValueAt(index);
        return orderIds.get(index);
    }

    void materializeResponseOrder(long orderId) {
        commandOrderSources.clear();
        Order order = owner.runtimeOrder(orderId);
        commandSingleOrder = order;
    }

    private Order responseOrder(OrderCommand pending, long orderId) {
        if (pending != null && pending.laneResultPrepared()) return pending.laneResultOrder(orderId);
        return owner.runtimeOrder(orderId);
    }

    private String responseOrderSymbol(OrderCommand pending, long orderId, Order order) {
        if (pending != null && pending.laneResultPrepared()) return pending.laneResultSymbol(orderId);
        return owner.identities().instrumentId(order.symbolId());
    }

    private void materializeResponseOrder(OrderCommand pending, long orderId) {
        commandOrderSources.clear();
        commandSingleOrder = responseOrder(pending, orderId);
    }

    private void materializeResponseOrders(OrderCommand pending, long firstOrderId, long secondOrderId) {
        commandOrderSources.clear();
        Order first = responseOrder(pending, firstOrderId);
        Order second = responseOrder(pending, secondOrderId);
        if (first == null) {
            if (second == null) {
                commandSingleOrder = null;
            } else commandSingleOrder = second;
        } else if (second == null) {
            commandSingleOrder = first;
        } else {
            commandSingleOrder = null;
            commandOrderSources.add(first, responseOrderSymbol(pending, firstOrderId, first));
            commandOrderSources.add(second, responseOrderSymbol(pending, secondOrderId, second));
        }
    }

    public byte[] commandResultData() { return commandResultData(null, null); }

    public byte[] commandResultData(OrderCommand pending, OrderMatchingResult matchingResult) {
        if (commandRiskScanControl != null) {
            return setResponse(CoreRiskScanControlCodec.encodeView(commandRiskScanControl));
        }
        if (commandFundingProgress != null) return setResponse(CoreFundingProgressCodec.encode(commandFundingProgress));
        if (commandLiquidationProgress != null) {
            return setResponse(CoreLiquidationProgressCodec.encode(commandLiquidationProgress));
        }
        if (commandLiquidationBatchResult != null) {
            return setResponse(CoreLiquidationBatchResultCodec.encode(commandLiquidationBatchResult));
        }
        if (commandSettlementProgress != null) {
            return setResponse(CoreSettlementProgressCodec.encode(commandSettlementProgress));
        }
        if (commandTriggerOrderViews != null) {
            return setResponse(com.surprising.aeron.protocol.CoreTriggerOrderCodec.encodeList(commandTriggerOrderViews));
        }
        if (pending != null) {
            byte[] prepared = pending.lanePreparedResponse();
            if (pending.laneResultPrepared()) {
                if (prepared == null) throw new IllegalStateException("Lane response was not encoded");
                return setResponse(prepared, 0, pending.lanePreparedResponseLength());
            }
        }
        if (commandSingleOrder == null && commandOrderSources.isEmpty()) return setResponse(EMPTY_RESULT);
        if (pending == null || matchingResult == null) return setResponse(EMPTY_RESULT);
        try {
            if (commandSingleOrder != null) {
                commandSingleOrderSource.set(commandSingleOrder, owner.identities().instrumentId(commandSingleOrder.symbolId()));
                int length = CoreCommandResultCodec.encodedSingleOrderLength(commandSingleOrderSource);
                byte[] destination = prepareResponseStorage(length);
                responseLength = CoreCommandResultCodec.encodeSingleOrderInto(
                        commandSingleOrderSource, destination, responseOffset);
                return destination;
            }
            if (!commandOrderSources.isEmpty()) {
                int length = CoreCommandResultCodec.encodedLength(commandOrderSources, List.of());
                byte[] destination = prepareResponseStorage(length);
                responseLength = CoreCommandResultCodec.encodeInto(
                        commandOrderSources, List.of(), destination, responseOffset);
                return destination;
            }
            return setResponse(EMPTY_RESULT);
        } catch (IllegalArgumentException exception) {
            return setResponse(EMPTY_RESULT);
        }
    }

    private byte[] setResponse(byte[] response) {
        discardResponseStorage();
        responseStorage = response == null ? EMPTY_RESULT : response;
        responseOffset = 0;
        responseLength = responseStorage.length;
        return responseStorage;
    }

    private byte[] setResponse(byte[] response, int offset, int length) {
        discardResponseStorage();
        if (response == null || length == 0) return setResponse(EMPTY_RESULT);
        if (offset < 0 || length < 0 || offset > response.length - length) {
            throw new IllegalArgumentException("invalid prepared Lane response");
        }
        responseStorage = response;
        responseOffset = offset;
        responseLength = length;
        return responseStorage;
    }

    private byte[] prepareResponseStorage(int length) {
        discardResponseStorage();
        responseOffset = 0;
        responseLength = length;
        responseStorage = responseSlotPool.acquire(length);
        return responseStorage;
    }

    private void discardResponseStorage() {
        if (responseStorage != EMPTY_RESULT) responseSlotPool.release(responseStorage);
        responseStorage = EMPTY_RESULT;
        responseOffset = 0;
        responseLength = 0;
    }

    public void transferResponseOwnership() {
        responseStorage = EMPTY_RESULT;
        responseOffset = 0;
        responseLength = 0;
    }

    public int responseDataOffset() { return responseOffset; }
    public int responseDataLength() { return responseLength; }

    /** Owner 当前提交作用域使用的可增长只读列表门面，底层订单源适配器按历史最高用量复用。清列表只释放引用，编码器不能长期保留这些源。 */
    private static final class OrderSourceList extends AbstractList<CoreOrderStateSource> implements RandomAccess {
        private OrderSource[] values;
        @Getter(onMethod_ = {@Override})
        private int size;

        private OrderSourceList(int initialCapacity) { values = new OrderSource[initialCapacity]; }

        private void add(Order order, String instrumentId) {
            if (size == values.length) values = java.util.Arrays.copyOf(values, Math.multiplyExact(values.length, 2));
            OrderSource source = values[size];
            if (source == null) values[size] = source = new OrderSource();
            source.set(order, instrumentId);
            size++;
        }

        @Override public void clear() {
            for (int index = 0; index < size; index++) values[index].clear();
            size = 0;
        }

        @Override public CoreOrderStateSource get(int index) {
            if (index < 0 || index >= size) throw new IndexOutOfBoundsException(index);
            return values[index];
        }
    }

    /** 直接绑定 primitive 变更集合的 List 只读门面，提交挂起后由原槽接手集合，恢复时重新绑定。不能跨命令把门面当作独立 ID 快照。 */
    private static final class MutableLongListView extends AbstractList<Long> implements RandomAccess, PrimitiveLongView {
        private PrimitiveLongChangeSet values;

        void bind(PrimitiveLongChangeSet values) { this.values = values; }

        @Override public Long get(int index) { return values.valueAt(index); }
        @Override public int size() { return values == null ? 0 : values.size(); }
        @Override public int primitiveSize() { return size(); }
        @Override public long primitiveValueAt(int index) { return values.valueAt(index); }
    }
}
