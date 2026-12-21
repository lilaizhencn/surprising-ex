package com.surprising.aeron.service.core.change;

import com.surprising.aeron.model.CoreTriggerOrderState;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.service.account.*;
import com.surprising.aeron.service.core.AccountBook;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.service.risk.*;
import lombok.Getter;
import lombok.Setter;
import lombok.experimental.Accessors;
import org.eclipse.collections.api.map.primitive.LongLongMap;
import org.eclipse.collections.impl.list.mutable.primitive.LongArrayList;
import org.eclipse.collections.impl.set.mutable.primitive.LongHashSet;

/** Owner 内联执行账户提交，待收集时发布元数据并回收事件。 */
@Accessors(fluent = true, chain = false)
public final class AccountPartitionCommit implements AccountLaneCommand {
    private final LongArrayList users = new LongArrayList(4);
    private volatile boolean complete;
    private boolean commitUsers;
    private AccountBook accountBook;
    @Getter private long coreSequence;
    private OrderResultTarget resultTarget;
    private IdIndex identities;
    private LongArrayList metadataOrderIds;
    private StateChangeBuffer.Orders metadataOrders;
    private long metadataTimestamp, metadataPosition;
    private LongArrayList triggerCancelIds;
    private int canceledTriggers;

    public void prepareTriggerCancellations(Iterable<Long> ids) {
        if (ids == null) return;
        int count = 0;
        for (Long id : ids) {
            if (id == null) continue;
            var trigger = accountBook.triggerRoute(id);
            if (trigger == null
                    || trigger.status()
                            != com.surprising.aeron.protocol.CoreProtocolModels
                                    .CoreTriggerOrderStatus.PENDING) continue;
            if (!trigger.cancelRevisionAvailable())
                throw new ArithmeticException("trigger revision overflow");
            accountBook.accountLaneId(trigger.userId());
            if (triggerCancelIds == null) triggerCancelIds = new LongArrayList(4);
            triggerCancelIds.add(id);
            count++;
        }
        Math.addExact(accountBook.revision(), count);
    }

    private void cancelClosingTriggers(AccountPartition lane) {
        if (triggerCancelIds == null || triggerCancelIds.isEmpty()) return;
        accountBook.enterLaneCommandScope(lane);
        try {
            LongArrayList ids = triggerCancelIds;
            for (int index = 0; index < ids.size(); index++)
                if (accountBook.triggerOrders().cancelPendingTriggerOrderForCommit(ids.get(index)))
                    canceledTriggers++;
        } finally {
            accountBook.exitLaneCommandScope(lane);
        }
    }

    private final org.eclipse.collections.api.block.procedure.primitive.LongLongProcedure
            collectMetadataOrder =
                    (orderId, userId) -> {
                        if (userId == 0) return;
                        accountBook.accountLaneId(userId);
                        metadataOrderIds.add(orderId);
                    };

    public void prepareMetadata(LongLongMap orderUsers, long timestamp, long position) {
        if (orderUsers == null || orderUsers.isEmpty()) return;
        CoreGuards.rejectIf(timestamp < 0 || position < 0, "invalid commit metadata");
        metadataTimestamp = timestamp;
        metadataPosition = position;
        if (metadataOrderIds == null) metadataOrderIds = new LongArrayList(4);
        orderUsers.forEachKeyValue(collectMetadataOrder);
        if (metadataOrderIds.isEmpty()) return;
        if (metadataOrders == null) metadataOrders = new StateChangeBuffer.Orders();
        metadataOrders.ensureCapacity(metadataOrderIds.size());
    }

    private void stampMetadata(AccountPartition lane) {
        if (metadataOrderIds == null || metadataOrderIds.isEmpty()) return;
        LongArrayList ids = metadataOrderIds;
        accountBook.enterLaneCommandScope(lane);
        try {
            for (int index = 0; index < ids.size(); index++) {
                long id = ids.get(index);
                Order order = lane.order(id);
                if (order == null) continue;
                if (order.updatedAtEpochMillis() == metadataTimestamp
                        && order.clusterPosition() == metadataPosition) continue;
                accountBook.accountRollback().captureUserBefore(order.userId());
                accountBook.accountRollback().captureOrderMetadataBefore(order);
                order.applyCommitMetadataInPlace(metadataTimestamp, metadataPosition);
                metadataOrders.put(id, order);
                if (!users.contains(order.userId())) users.add(order.userId());
            }
        } finally {
            accountBook.exitLaneCommandScope(lane);
        }
    }

    private void publishMetadata() {
        if (canceledTriggers != 0) {
            accountBook.flushPublishedChanges(0);
            accountBook.setMetadata(
                    accountBook.productLine(),
                    Math.addExact(accountBook.revision(), canceledTriggers));
        }
        if (metadataOrders == null || metadataOrders.isEmpty()) return;
        accountBook.orderChanges().adopt(0, metadataOrders);
        users.forEach(accountBook::changedUser);
    }

    public void prepare(long sequence, LongArrayList affectedUsers, AccountBook owner) {
        CoreGuards.rejectStateIf(
                sequence <= 0
                        || affectedUsers == null
                        || owner == null
                        || coreSequence != 0
                        || complete,
                "invalid Account Lane commit event");
        coreSequence = sequence;
        accountBook = owner;
        commitUsers = !affectedUsers.isEmpty();
        users.addAll(affectedUsers);
    }

    public void prepareResponse(OrderResultTarget target, IdIndex registry, int laneId) {
        CoreGuards.rejectIf(
                target == null || registry == null || laneId != 0,
                "batch response requires its account Lane");
        resultTarget = target;
        identities = registry;
    }

    @Override
    public void execute(AccountPartition lane) {
        CoreGuards.rejectStateIf(
                accountBook == null || accountBook.accountLane(0) != lane,
                "Account Lane commit reached an unrelated lane");
        CoreGuards.rejectStateIf(complete, "Account Lane committed the same sequence twice");
        cancelClosingTriggers(lane);
        stampMetadata(lane);
        if (commitUsers) accountBook.applyLaneUsers(lane, users, coreSequence);
        if (resultTarget != null) OrderResultTarget.captureFinal(resultTarget, identities, lane);
        lane.recordSettlementOperation();
        complete = true;
    }

    public long requiredLaneMask() {
        return coreSequence == 0 ? 0 : 1;
    }

    public long committedLaneMask() {
        return commitUsers ? 1 : 0;
    }

    public long completedLaneMask() {
        return complete ? 1 : 0;
    }

    public boolean complete() {
        return complete;
    }

    public void publishAndClear() {
        CoreGuards.rejectStateIf(!complete(), "incomplete Account Lane commit event");
        publishMetadata();
        reset();
    }

    public void discard() {
        CoreGuards.rejectStateIf(complete, "started Account Lane commit cannot be discarded");
        reset();
    }

    private void reset() {
        if (triggerCancelIds != null) triggerCancelIds.clear();
        if (metadataOrders != null) metadataOrders.clear();
        if (metadataOrderIds != null) metadataOrderIds.clear();
        canceledTriggers = 0;
        metadataTimestamp = metadataPosition = 0;
        users.clear();
        accountBook = null;
        coreSequence = 0;
        commitUsers = false;
        resultTarget = null;
        identities = null;
        complete = false;
    }

    /** 一个命令在一个账户 Lane 上的变化收据。Lane 保存值或待冻结活引用、终态订单身份及本边界持仓计数，发布完成后 Owner 才读取和接管。 */
    public static final class Delta {
        private boolean publicationPrepared;
        private long[] terminalOrderIds = new long[4];
        private long[] terminalOrderUsers = new long[4];
        private String[] terminalOrderClients = new String[4];
        @Getter private int terminalOrderCount;
        @Getter @Setter int completedPending;
        private Order[] retiredOrders = new Order[4];
        private int retiredOrderCount;

        public void retiredOrder(Order order) {
            if (retiredOrderCount == retiredOrders.length)
                retiredOrders = java.util.Arrays.copyOf(retiredOrders, retiredOrders.length * 2);
            retiredOrders[retiredOrderCount++] = order;
        }

        public void returnRetiredOrders(AccountPartition lane) {
            for (int index = 0; index < retiredOrderCount; index++) {
                lane.returnRetiredOrder(retiredOrders[index]);
                retiredOrders[index] = null;
            }
            retiredOrderCount = 0;
        }

        public void ensureTerminalCapacity(int expectedCount) {
            if (expectedCount <= terminalOrderIds.length) return;
            int capacity = terminalOrderIds.length;
            while (capacity < expectedCount) capacity = Math.multiplyExact(capacity, 2);
            terminalOrderIds = java.util.Arrays.copyOf(terminalOrderIds, capacity);
            terminalOrderUsers = java.util.Arrays.copyOf(terminalOrderUsers, capacity);
            terminalOrderClients = java.util.Arrays.copyOf(terminalOrderClients, capacity);
        }

        public void recordTerminalOrder(Order value) {
            if (terminalOrderCount == terminalOrderIds.length)
                ensureTerminalCapacity(Math.addExact(terminalOrderCount, 1));
            terminalOrderIds[terminalOrderCount] = value.orderId();
            terminalOrderUsers[terminalOrderCount] = value.userId();
            terminalOrderClients[terminalOrderCount] = value.clientOrderId();
            terminalOrderCount++;
        }

        public void preparePublication() {
            CoreGuards.rejectStateIf(publicationPrepared, "Lane publication already prepared");
            if (terminalOrderCount == 0) {
                orders.forEach((orderId, order) -> {
                    if (order != null && order.status().terminal()) recordTerminalOrder(order);
                });
            }
            orders.freezeValues();
            reservations.freezeValues();
            publicationPrepared = true;
        }

        public long terminalOrderId(int index) {
            return terminalOrderIds[index];
        }

        public long terminalOrderUser(int index) {
            return terminalOrderUsers[index];
        }

        public String terminalOrderClient(int index) {
            return terminalOrderClients[index];
        }

        StateChangeBuffer<CoreTriggerOrderState> triggers;
        StateChangeBuffer<com.surprising.aeron.model.CoreAlgoOrderState> algos;
        @Getter @Setter int closedTriggerCount;
        final StateChangeBuffer.Users users = new StateChangeBuffer.Users();
        @Getter final StateChangeBuffer.Orders orders = new StateChangeBuffer.Orders();
        final StateChangeBuffer.Reservations reservations = new StateChangeBuffer.Reservations();
        @Getter final StateChangeBuffer.Positions positions = new StateChangeBuffer.Positions();
        final StateChangeBuffer<RiskScanner.LiquidationOrder> liquidations =
                new StateChangeBuffer<>();
        final StateChangeBuffer.Indexed<RiskMarginCalculator.Snapshot, Boolean> riskSnapshots =
                new StateChangeBuffer.Indexed<>();
        final LongHashSet removedOrderRoutes = new LongHashSet();
        final LongHashSet removedReservationRoutes = new LongHashSet();

        public void ensureOrderCheckCapacity(int expectedOrders) {
            users.ensureCapacity(1);
            orders.ensureCapacity(expectedOrders);
            reservations.ensureCapacity(expectedOrders);
        }

        public void ensureOrderCapacity(int expectedOrders) {
            users.ensureCapacity(expectedOrders * 2);
            orders.ensureCapacity(expectedOrders);
            reservations.ensureCapacity(expectedOrders);
            positions.ensureCapacity(expectedOrders * 2);
        }

        public void putUser(long key, UserAccount value) {
            users.put(key, value);
        }

        public void putOrder(long key, Order value) {
            orders.putLive(key, value);
        }

        public void putReservation(long key, OrderFundsReservation value) {
            reservations.putLive(key, value);
        }

        public void freezeControlValues() {
            orders.freezeValues();
            reservations.freezeValues();
        }

        public void putPosition(long key, Position value) {
            positions.put(key, value);
        }

        public void putLiquidation(long key, RiskScanner.LiquidationOrder value) {
            liquidations.put(key, value);
        }

        public void putRiskSnapshot(long key, RiskMarginCalculator.Snapshot value) {
            riskSnapshots.put(key, value);
        }

        public void preparePositionRetirement(AccountPartition lane) {
            lane.assertOwner();
            for (int index = 0; index < riskSnapshots.size(); index++) {
                if (riskSnapshots.valueAt(index) != null) continue;
                long key = riskSnapshots.keyAt(index);
                riskSnapshots.putPrepared(key, lane.position(key) == null);
            }
        }

        public void removeOrderRoute(long orderId) {
            removedOrderRoutes.add(orderId);
        }

        public void removeReservationRoute(long orderId) {
            removedReservationRoutes.add(orderId);
        }

        public void drainTo(
                AccountBook state,
                com.surprising.aeron.support.collection.PrimitiveLongChangeSet changedUsers,
                com.surprising.aeron.support.collection.PrimitiveLongChangeSet changedOrders) {
            if (changedUsers != null || changedOrders != null) {
                users.forEach((userId, ignored) -> {
                    if (changedUsers != null) changedUsers.add(userId);
                });
                orders.forEach((orderId, ignored) -> {
                    if (changedOrders != null) changedOrders.add(orderId);
                });
                reservations.forEach((orderId, reservation) -> {
                    if (changedOrders != null) changedOrders.add(orderId);
                    if (changedUsers != null && reservation != null)
                        changedUsers.add(reservation.userId());
                });
                positions.forEach((positionKey, position) -> {
                    if (changedUsers != null && position != null)
                        changedUsers.add(position.userId());
                });
                if (changedOrders != null) removedOrderRoutes.forEach(changedOrders::add);
            }
            users.clear();
            orders.clear();
            reservations.clear();
            positions.clear();
            liquidations.clear();
            for (int index = 0; index < riskSnapshots.size(); index++) {
                long key = riskSnapshots.keyAt(index);
                if (riskSnapshots.valueAt(index) == null) state.removeRiskPositionIdentity(key);
                else state.addRiskPositionIdentity(key);
            }
            riskSnapshots.clear();
            if (!removedOrderRoutes.isEmpty()) removedOrderRoutes.clear();
            if (!removedReservationRoutes.isEmpty()) removedReservationRoutes.clear();
        }

        public void commitTerminalToOwner(
                AccountBook state,
                int laneId,
                AccountBook.TerminalOrderSink terminalOrderSink,
                com.surprising.aeron.support.collection.PrimitiveLongChangeSet changedUsers,
                com.surprising.aeron.support.collection.PrimitiveLongChangeSet changedOrders) {
            publishTriggersToOwner(state);
            if (closedTriggerCount != 0) {
                state.restoreRevision(Math.addExact(state.revision(), closedTriggerCount));
                closedTriggerCount = 0;
            }
            CoreGuards.rejectStateIf(
                    !publicationPrepared, "Lane terminal publication is not prepared");
            publishPreparedToOwner(state, changedUsers, changedOrders);
            if (terminalOrderSink != null && terminalOrderCount != 0)
                terminalOrderSink.acceptBatch(this);
            for (int index = 0; index < liquidations.size(); index++)
                state.changedLiquidations()
                        .put(liquidations.keyAt(index), liquidations.valueAt(index));
            liquidations.clear();
            for (int index = 0; index < riskSnapshots.size(); index++) {
                long key = riskSnapshots.keyAt(index);
                RiskMarginCalculator.Snapshot value = riskSnapshots.valueAt(index);
                state.changedRiskSnapshots()
                        .putIndexed(
                                key,
                                value,
                                riskSnapshots.hasPreparedAt(index),
                                riskSnapshots.preparedAt(index));
                if (value == null) state.removeRiskPositionIdentity(key);
                else state.addRiskPositionIdentity(key);
            }
            riskSnapshots.clear();
            state.orderChanges().adopt(laneId, orders);
            state.positionChanges().adopt(laneId, positions);
        }

        private void publishPreparedToOwner(
                AccountBook state,
                com.surprising.aeron.support.collection.PrimitiveLongChangeSet changedUsers,
                com.surprising.aeron.support.collection.PrimitiveLongChangeSet changedOrders) {
            for (int index = 0; index < users.size(); index++) {
                long id = users.keyAt(index);
                if (changedUsers != null) changedUsers.add(id);
                state.changedUser(id);
                state.captureUserMetadata(users.valueAt(index));
            }
            users.clear();
            for (int index = 0; index < orders.size(); index++) {
                long id = orders.keyAt(index);
                if (changedOrders != null) changedOrders.add(id);
            }
            for (int index = 0; index < reservations.size(); index++) {
                long id = reservations.keyAt(index);
                OrderFundsReservation value = reservations.valueAt(index);
                if (changedOrders != null) changedOrders.add(id);
                if (changedUsers != null && value != null) changedUsers.add(value.userId());
                state.changedReservation(id);
                state.captureReservation(value);
            }
            reservations.clear();
            for (int index = 0; index < positions.size(); index++) {
                long id = positions.keyAt(index);
                Position value = positions.valueAt(index);
                if (changedUsers != null && value != null) changedUsers.add(value.userId());
            }
            if (!removedOrderRoutes.isEmpty()) {
                if (changedOrders != null) removedOrderRoutes.forEach(changedOrders::add);
                removedOrderRoutes.clear();
            }
            if (!removedReservationRoutes.isEmpty()) removedReservationRoutes.clear();
            publicationPrepared = false;
        }

        public void commitBatchOrderCheckToOwner(AccountBook state, int laneId) {
            CoreGuards.rejectIf(
                    state == null || laneId < 0 || laneId >= state.accountLaneCount(),
                    "invalid batch admission owner handoff");
            publishTriggersToOwner(state);
            if (closedTriggerCount != 0) {
                state.restoreRevision(Math.addExact(state.revision(), closedTriggerCount));
                closedTriggerCount = 0;
            }
            for (int index = 0; index < users.size(); index++)
                state.changedUser(users.keyAt(index));
            for (int index = 0; index < reservations.size(); index++)
                state.changedReservation(reservations.keyAt(index));
            state.orderChanges().adopt(laneId, orders);
            state.positionChanges().adopt(laneId, positions);
            for (int index = 0; index < liquidations.size(); index++)
                state.changedLiquidations()
                        .put(liquidations.keyAt(index), liquidations.valueAt(index));
            for (int index = 0; index < riskSnapshots.size(); index++)
                state.changedRiskSnapshots()
                        .putIndexed(
                                riskSnapshots.keyAt(index),
                                riskSnapshots.valueAt(index),
                                riskSnapshots.hasPreparedAt(index),
                                riskSnapshots.preparedAt(index));
            if (!removedOrderRoutes.isEmpty()) removedOrderRoutes.clear();
            if (!removedReservationRoutes.isEmpty()) removedReservationRoutes.clear();
        }

        public void putAlgo(long id, com.surprising.aeron.model.CoreAlgoOrderState value) {
            if (algos == null) algos = new StateChangeBuffer<>();
            algos.put(id, value);
        }

        public void putTrigger(long id, CoreTriggerOrderState value) {
            if (triggers == null) triggers = new StateChangeBuffer<>();
            triggers.put(id, value);
        }

        public void publishTriggersToOwner(AccountBook state) {
            if (algos != null) algos.drainTo(state.changedAlgoOrders()::put);
            if (triggers == null || triggers.isEmpty()) return;
            triggers.forEach((id, value) -> {
                state.changedTriggerOrders().put(id, value);
            });
            triggers.clear();
        }

        public void recordControlChanges(AccountBook state, int laneId) {
            for (int index = 0; index < users.size(); index++) {
                state.changedUser(users.keyAt(index));
                state.captureUserMetadata(users.valueAt(index));
            }
            for (int index = 0; index < reservations.size(); index++) {
                state.changedReservation(reservations.keyAt(index));
                state.captureReservation(reservations.valueAt(index));
            }
            state.orderChanges().adopt(laneId, orders);
            state.positionChanges().adopt(laneId, positions);
            for (int index = 0; index < liquidations.size(); index++)
                state.changedLiquidations()
                        .put(liquidations.keyAt(index), liquidations.valueAt(index));
            for (int index = 0; index < riskSnapshots.size(); index++)
                state.changedRiskSnapshots()
                        .putIndexed(
                                riskSnapshots.keyAt(index),
                                riskSnapshots.valueAt(index),
                                riskSnapshots.hasPreparedAt(index),
                                riskSnapshots.preparedAt(index));
        }

        public void clear() {
            completedPending = 0;
            closedTriggerCount = 0;
            java.util.Arrays.fill(retiredOrders, 0, retiredOrderCount, null);
            retiredOrderCount = 0;
            if (triggers != null) triggers.clear();
            if (algos != null) algos.clear();
            publicationPrepared = false;
            java.util.Arrays.fill(terminalOrderClients, 0, terminalOrderCount, null);
            terminalOrderCount = 0;
            users.clear();
            orders.clear();
            reservations.clear();
            positions.clear();
            liquidations.clear();
            riskSnapshots.clear();
            if (!removedOrderRoutes.isEmpty()) removedOrderRoutes.clear();
            if (!removedReservationRoutes.isEmpty()) removedReservationRoutes.clear();
        }
    }
}
