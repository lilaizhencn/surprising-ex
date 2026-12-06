package com.surprising.aeron.service.settlement;

import com.surprising.aeron.exception.CoreStateRejectedException;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.account.*;
import com.surprising.aeron.service.core.AccountBook;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.core.index.ActiveOrderIndex;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.matcher.OrderBookEngine.CancellationOrder;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.service.product.ProductTradingRules;
import com.surprising.aeron.service.treasury.*;
import java.util.*;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import org.eclipse.collections.impl.list.mutable.primitive.LongArrayList;

/**
 * 在线到期或固定价格结算的续步入口。Owner 校验命令后保存本页工作对象，按原控制派发器依次让账户 Lane 撤单、准备后值、应用账户，让 System Ledger
 * 核对保险并记录财库及进度。Owner 通过 poll 收集完成状态。
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class ContractExpirySettlementService {
    public static SettlementWork prepare(
            SettlementWork reuse,
            SettleInstrumentCommand command,
            Iterable<Long> indexedUserIds,
            ActiveOrderIndex activeOrderIndex,
            AccountBook accountBook,
            IdIndex identities) {
        CoreGuards.rejectIf(
                command == null
                        || indexedUserIds == null
                        || activeOrderIndex == null
                        || accountBook == null
                        || identities == null,
                "invalid asynchronous runtime settlement");
        CoreInstrument instrument = requireInstrument(accountBook, command);
        int symbolId = identities.symbolId(instrument.instrumentIdValue());
        long previousSettlement = accountBook.systemFunds().lifecycleSettlement(symbolId);
        if (command.settlementId() < previousSettlement) {
            throw new CoreStateRejectedException(
                    "STALE_SETTLEMENT_ID", "settlement id must increase");
        }
        if (command.settlementId() == previousSettlement) {
            CoreSettlementProgressView completed =
                    new CoreSettlementProgressView(command.settlementId(), true, true, 0, 0, 0, 0);
            return reuse == null || !reuse.reusable()
                    ? SettlementWork.completed(accountBook, completed)
                    : reuse.resetCompleted(accountBook, completed);
        }
        ProductTradingRules kernel = ProductTradingRules.forInstrument(instrument);
        kernel.validateLifecycleSettlement(instrument, command);
        SystemFunds.LifecycleProgressRuntime previousProgress =
                accountBook.systemFunds().lifecycleProgress(symbolId);
        validateProgress(previousProgress, command);
        boolean ordersComplete = previousProgress != null && previousProgress.ordersComplete();
        List<CancellationOrder> selectedOrders = List.of();
        boolean moreOrders = false;
        if (!ordersComplete) {
            var page =
                    activeOrderIndex.lifecycleOrders(
                            0,
                            instrument.instrumentId(),
                            command.cursorOrderId(),
                            command.maxOrders());
            selectedOrders = page.orders();
            moreOrders = page.nextCursorOrderId() != 0;
        }
        int assetId = identities.assetId(instrument.settleAsset());
        if (reuse == null || !reuse.reusable()) {
            return new SettlementWork(
                    command,
                    accountBook,
                    instrument,
                    kernel,
                    symbolId,
                    assetId,
                    selectedOrders,
                    moreOrders,
                    indexedUserIds);
        }
        return reuse.reset(
                command,
                accountBook,
                instrument,
                kernel,
                symbolId,
                assetId,
                selectedOrders,
                moreOrders,
                indexedUserIds);
    }

    /** 由命令槽持有的一页在线结算工作。Owner 推进阶段，账户 Lane 只写自己的账户，账本只写财库与进度。对象和缓冲可以重用，使用前必须满足继承的回收条件，不能保留跨代页面引用。 */
    public static final class SettlementWork extends SystemLedgerCommand
            implements java.util.function.IntFunction<Object> {
        /** Owner 轮询所处的执行或等待位置。 */
        private enum Phase {
            CANCEL,
            CANCEL_WAIT,
            PREPARE_WAIT,
            BUDGET_WAIT,
            APPLY_WAIT,
            FINAL_WAIT,
            DONE
        }

        /** 同一工作对象当前交给账本执行的财务操作。 */
        private enum FinancialPhase {
            ORDER_PROGRESS,
            INSURANCE,
            FINAL
        }

        private SettleInstrumentCommand command;
        private CoreInstrument instrument;
        private ProductTradingRules kernel;
        private int symbolId, assetId;
        private List<CancellationOrder> selectedOrders;
        private boolean moreOrders;
        private AccountExposureIndex.Page userPage;
        private Iterable<Long> indexedUserIds;
        private final LongArrayList[] usersByLane;
        private final ArrayList<CancellationOrder>[] ordersByLane;
        private long orderLaneMask;
        private long userLaneMask;
        private Phase phase;
        private List<UserSettlement>[] prepared;
        private CoreSettlementProgressView result;
        private FinancialPhase financialPhase;
        private boolean budgetSufficient;
        private long requiredInsurance, nextOrderCursor;
        private long[] clearingByLane;

        private SettlementWork(
                SettleInstrumentCommand command,
                AccountBook accountBook,
                CoreInstrument instrument,
                ProductTradingRules kernel,
                int symbolId,
                int assetId,
                List<CancellationOrder> selectedOrders,
                boolean moreOrders,
                Iterable<Long> indexedUserIds) {
            int laneCount = accountBook.topology().accountLaneCount();
            this.usersByLane = new LongArrayList[laneCount];
            for (int lane = 0; lane < laneCount; lane++) usersByLane[lane] = new LongArrayList();
            this.ordersByLane = newLaneOrderGroups(laneCount);
            reset(
                    command,
                    accountBook,
                    instrument,
                    kernel,
                    symbolId,
                    assetId,
                    selectedOrders,
                    moreOrders,
                    indexedUserIds);
        }

        @SuppressWarnings("unchecked")
        private SettlementWork(AccountBook accountBook, CoreSettlementProgressView result) {
            initializeLedgerCommand(accountBook);
            this.command = null;
            this.instrument = null;
            this.kernel = null;
            this.symbolId = this.assetId = 0;
            this.selectedOrders = List.of();
            this.moreOrders = false;
            this.userPage = null;
            this.usersByLane = new LongArrayList[accountBook.topology().accountLaneCount()];
            for (int lane = 0; lane < usersByLane.length; lane++)
                usersByLane[lane] = new LongArrayList();
            this.ordersByLane =
                    (ArrayList<CancellationOrder>[])
                            new ArrayList<?>[accountBook.topology().accountLaneCount()];
            this.orderLaneMask = this.userLaneMask = 0;
            this.phase = Phase.DONE;
            this.result = result;
        }

        @SuppressWarnings("unchecked")
        private static ArrayList<CancellationOrder>[] newLaneOrderGroups(int laneCount) {
            return (ArrayList<CancellationOrder>[]) new ArrayList<?>[laneCount];
        }

        @SuppressWarnings("unchecked")
        private SettlementWork reset(
                SettleInstrumentCommand command,
                AccountBook accountBook,
                CoreInstrument instrument,
                ProductTradingRules kernel,
                int symbolId,
                int assetId,
                List<CancellationOrder> selectedOrders,
                boolean moreOrders,
                Iterable<Long> indexedUserIds) {
            initializeLedgerCommand(accountBook);
            CoreGuards.rejectStateIf(
                    usersByLane.length != accountBook.topology().accountLaneCount(),
                    "settlement continuation lane topology changed");
            this.command = command;
            this.instrument = instrument;
            this.kernel = kernel;
            this.symbolId = symbolId;
            this.assetId = assetId;
            this.selectedOrders = selectedOrders;
            this.moreOrders = moreOrders;
            this.userPage = null;
            this.indexedUserIds = indexedUserIds;
            for (LongArrayList users : usersByLane) users.clear();
            for (ArrayList<CancellationOrder> orders : ordersByLane)
                if (orders != null) orders.clear();
            for (CancellationOrder order : selectedOrders) {
                if (order == null) continue;
                int lane = accountBook.topology().accountLaneId(order.userId());
                ArrayList<CancellationOrder> group = ordersByLane[lane];
                if (group == null) ordersByLane[lane] = group = new ArrayList<>();
                group.add(order);
            }
            this.orderLaneMask = laneMask(ordersByLane);
            this.userLaneMask = laneMask(usersByLane);
            if (prepared == null || prepared.length != usersByLane.length)
                prepared = (List<UserSettlement>[]) new List<?>[usersByLane.length];
            else Arrays.fill(prepared, null);
            if (clearingByLane == null) clearingByLane = new long[usersByLane.length];
            else Arrays.fill(clearingByLane, 0);
            budgetSufficient = false;
            requiredInsurance = nextOrderCursor = 0;
            financialPhase = null;
            this.result = null;
            this.phase = selectedOrders.isEmpty() ? Phase.CANCEL_WAIT : Phase.CANCEL;
            selectAccountUsers();
            return this;
        }

        private void selectAccountUsers() {
            userPage =
                    moreOrders
                            ? null
                            : AccountExposureIndex.Page.select(
                                    indexedUserIds, command.cursorUserId(), command.maxUsers());
            List<Long> selectedUserIds = userPage == null ? List.of() : userPage.userIds();
            for (long user : selectedUserIds)
                usersByLane[accountBook.topology().accountLaneId(user)].add(user);
            userLaneMask = laneMask(usersByLane);
            indexedUserIds = null;
        }

        public List<Long> selectedUsers() {
            return userPage == null ? List.of() : userPage.userIds();
        }

        private SettlementWork resetCompleted(
                AccountBook accountBook, CoreSettlementProgressView result) {
            initializeLedgerCommand(accountBook);
            this.command = null;
            this.instrument = null;
            this.kernel = null;
            this.symbolId = this.assetId = 0;
            this.selectedOrders = List.of();
            this.userPage = null;
            this.moreOrders = false;
            this.orderLaneMask = this.userLaneMask = 0;
            indexedUserIds = null;
            for (LongArrayList users : usersByLane) users.clear();
            for (ArrayList<CancellationOrder> orders : ordersByLane)
                if (orders != null) orders.clear();
            if (prepared != null) Arrays.fill(prepared, null);
            this.result = result;
            this.phase = Phase.DONE;
            return this;
        }

        public void clearReferences() {
            indexedUserIds = null;
            command = null;
            instrument = null;
            kernel = null;
            selectedOrders = List.of();
            userPage = null;
            result = null;
            phase = Phase.DONE;
            for (LongArrayList users : usersByLane) users.clear();
            for (ArrayList<CancellationOrder> orders : ordersByLane)
                if (orders != null) orders.clear();
            if (prepared != null) Arrays.fill(prepared, null);
        }

        static SettlementWork completed(
                AccountBook accountBook, CoreSettlementProgressView result) {
            return new SettlementWork(accountBook, result);
        }

        public boolean poll() {
            accountBook.assertOwner();
            if (phase == Phase.DONE) return true;
            switch (phase) {
                case CANCEL -> {
                    phase = Phase.CANCEL_WAIT;
                    accountBook.dispatchControlLanes(orderLaneMask, this);
                    return false;
                }
                case CANCEL_WAIT -> {
                    if (orderLaneMask != 0 && !accountBook.pollControlLanes()) return false;
                    if (moreOrders) {
                        nextOrderCursor =
                                selectedOrders.isEmpty()
                                        ? command.cursorOrderId()
                                        : selectedOrders.getLast().orderId();
                        financialPhase = FinancialPhase.ORDER_PROGRESS;
                        phase = Phase.FINAL_WAIT;
                        return false;
                    }
                    if (userLaneMask == 0) {
                        financialPhase = FinancialPhase.FINAL;
                        phase = Phase.FINAL_WAIT;
                        return false;
                    }
                    phase = Phase.PREPARE_WAIT;
                    accountBook.dispatchControlLanes(userLaneMask, this);
                    return false;
                }
                case PREPARE_WAIT -> {
                    if (!accountBook.pollControlLanes()) return false;
                    financialPhase = FinancialPhase.INSURANCE;
                    phase = Phase.BUDGET_WAIT;
                    return false;
                }
                case BUDGET_WAIT -> {
                    applyFinancialPhase();
                    if (!budgetSufficient) {
                        accountBook.setMetadata(
                                accountBook.productLine(),
                                Math.incrementExact(accountBook.revision()));
                        long cursor = command.cursorUserId();
                        result =
                                new CoreSettlementProgressView(
                                        command.settlementId(),
                                        false,
                                        true,
                                        0,
                                        cursor,
                                        selectedOrders.size(),
                                        0,
                                        requiredInsurance);
                        phase = Phase.DONE;
                        return true;
                    }
                    phase = Phase.APPLY_WAIT;
                    accountBook.dispatchControlLanes(userLaneMask, this);
                    return false;
                }
                case APPLY_WAIT -> {
                    if (!accountBook.pollControlLanes()) return false;
                    financialPhase = FinancialPhase.FINAL;
                    phase = Phase.FINAL_WAIT;
                    return false;
                }
                case FINAL_WAIT -> {
                    applyFinancialPhase();
                    accountBook.setMetadata(
                            accountBook.productLine(),
                            Math.addExact(
                                    accountBook.revision(), selectedOrders.isEmpty() ? 1 : 2));
                    if (financialPhase == FinancialPhase.ORDER_PROGRESS)
                        result =
                                new CoreSettlementProgressView(
                                        command.settlementId(),
                                        false,
                                        false,
                                        nextOrderCursor,
                                        0,
                                        selectedOrders.size(),
                                        0);
                    else {
                        boolean complete = userPage.complete() || userPage.userIds().isEmpty();
                        result =
                                new CoreSettlementProgressView(
                                        command.settlementId(),
                                        complete,
                                        true,
                                        0,
                                        complete ? 0 : userPage.nextCursorUserId(),
                                        selectedOrders.size(),
                                        userPage.userIds().size());
                    }
                    phase = Phase.DONE;
                    return true;
                }
                default -> throw new IllegalStateException("invalid settlement continuation phase");
            }
        }

        @Override
        public Object apply(int lane) {
            switch (phase) {
                case CANCEL_WAIT -> cancelOrdersOnLane(accountBook, ordersByLane[lane]);
                case PREPARE_WAIT ->
                        prepared[lane] =
                                prepareLane(
                                        accountBook,
                                        instrument,
                                        kernel,
                                        command,
                                        usersByLane[lane],
                                        symbolId,
                                        assetId);
                case APPLY_WAIT -> clearingByLane[lane] = applyLane(accountBook, prepared[lane]);
                default ->
                        throw new IllegalStateException(
                                "settlement lane operation outside dispatch phase");
            }
            return null;
        }

        private void applyFinancialPhase() {
            Math.addExact(
                    accountBook.revision(),
                    financialPhase == FinancialPhase.INSURANCE
                            ? 1
                            : selectedOrders.isEmpty() ? 1 : 2);
            accountBook.dispatchLedgerCommand(this);
            requireLedgerAccepted();
        }

        @Override
        protected boolean financialScopeComplete() {
            return financialPhase != FinancialPhase.INSURANCE || !budgetSufficient;
        }

        @Override
        protected void applyLedger(SystemFunds ledger) {
            if (financialPhase == FinancialPhase.ORDER_PROGRESS) {
                ledger.setLifecycleProgress(
                        symbolId,
                        new SystemFunds.LifecycleProgressRuntime(
                                command.settlementId(),
                                command.settlementPriceTicks(),
                                false,
                                nextOrderCursor,
                                0,
                                0));
                return;
            }
            if (financialPhase == FinancialPhase.INSURANCE) {
                requiredInsurance = 0;
                for (List<UserSettlement> plans : prepared) {
                    if (plans == null) continue;
                    for (UserSettlement plan : plans)
                        requiredInsurance = Math.addExact(requiredInsurance, plan.insurance());
                }
                budgetSufficient = requiredInsurance <= ledger.insurance(assetId);
                if (!budgetSufficient) {
                    long cursor = command.cursorUserId();
                    ledger.setLifecycleProgress(
                            symbolId,
                            new SystemFunds.LifecycleProgressRuntime(
                                    command.settlementId(),
                                    command.settlementPriceTicks(),
                                    true,
                                    0,
                                    cursor,
                                    requiredInsurance));
                } else if (requiredInsurance != 0) {
                    ledger.setInsurance(
                            assetId,
                            Math.subtractExact(ledger.insurance(assetId), requiredInsurance),
                            ledger.insuranceDeficit(assetId));
                }
                return;
            }
            long clearing = 0;
            boolean accountsSettled = false;
            for (int lane = 0; lane < prepared.length; lane++) {
                if (prepared[lane] == null || prepared[lane].isEmpty()) continue;
                clearing = Math.addExact(clearing, clearingByLane[lane]);
                accountsSettled = true;
            }
            if (accountsSettled)
                ledger.setClearingPnl(
                        assetId, Math.addExact(ledger.clearingPnl(assetId), clearing));
            boolean complete = userPage.complete() || userPage.userIds().isEmpty();
            if (complete) ledger.setLifecycleSettlement(symbolId, command.settlementId());
            else
                ledger.setLifecycleProgress(
                        symbolId,
                        new SystemFunds.LifecycleProgressRuntime(
                                command.settlementId(),
                                command.settlementPriceTicks(),
                                true,
                                0,
                                userPage.nextCursorUserId(),
                                0));
        }

        public CoreSettlementProgressView result() {
            CoreGuards.rejectStateIf(result == null, "settlement has not completed");
            return result;
        }
    }

    /** 一个用户尚未应用的结算后值。键与持仓数组保留原容量，只能应用非空持仓槽。 */
    record UserSettlement(
            AccountBalance balance,
            long[] keys,
            Position[] positions,
            long clearing,
            long insurance) {}

    static List<UserSettlement> prepareLane(
            AccountBook accountBook,
            CoreInstrument instrument,
            ProductTradingRules kernel,
            SettleInstrumentCommand command,
            LongArrayList users,
            int symbolId,
            int assetId) {
        ArrayList<UserSettlement> plans = new ArrayList<>();
        for (int userIndex = 0; userIndex < users.size(); userIndex++) {
            long userId = users.get(userIndex);
            if (accountBook.user(userId) == null) continue;
            LongArrayList indexedKeys =
                    accountBook.positionKeysForUserAndSymbolPrimitive(userId, symbolId);
            if (indexedKeys.isEmpty()) continue;
            long[] keys = new long[indexedKeys.size()];
            Position[] positions = new Position[keys.length];
            AccountBalance balance = accountBook.balance(userId, assetId);
            CoreGuards.rejectStateIf(balance == null, "settlement balance is missing");
            long available = balance.availableUnits();
            long locked = balance.lockedUnits();
            long crossPnl = 0, crossMargin = 0, totalPnl = 0, insurance = 0;
            int index = 0;
            for (int positionIndex = 0; positionIndex < indexedKeys.size(); positionIndex++) {
                long key = indexedKeys.get(positionIndex);
                Position position = accountBook.position(key);
                if (position == null || position.signedQuantitySteps() == 0) continue;
                long pnl =
                        kernel.lifecycleSettlementCashDeltaUnits(
                                instrument,
                                position.signedQuantitySteps(),
                                position.entryPriceTicks(),
                                command.settlementPriceTicks());
                totalPnl = Math.addExact(totalPnl, pnl);
                long margin = position.positionMarginUnits();
                locked = Math.subtractExact(locked, margin);
                if (position.marginMode() == CoreMarginMode.CROSS) {
                    crossPnl = Math.addExact(crossPnl, pnl);
                    crossMargin = Math.addExact(crossMargin, margin);
                } else {
                    long equity = Math.addExact(margin, pnl);
                    available = Math.addExact(available, Math.max(0, equity));
                    if (equity < 0) insurance = Math.addExact(insurance, Math.negateExact(equity));
                }
                keys[index] = key;
                positions[index++] =
                        new Position(
                                userId,
                                symbolId,
                                assetId,
                                position.marginMode(),
                                position.positionSide(),
                                position.instrument(),
                                0,
                                0,
                                0,
                                Math.addExact(position.realizedPnlUnits(), pnl),
                                0);
            }
            if (index == 0) continue;
            long equity = Math.addExact(Math.addExact(available, crossMargin), crossPnl);
            if (equity < 0) insurance = Math.addExact(insurance, Math.negateExact(equity));
            Math.incrementExact(accountBook.user(userId).revision());
            plans.add(
                    new UserSettlement(
                            new AccountBalance(userId, assetId, Math.max(0, equity), locked),
                            keys,
                            positions,
                            Math.negateExact(totalPnl),
                            insurance));
        }
        return plans;
    }

    static long applyLane(AccountBook accountBook, List<UserSettlement> plans) {
        long clearing = 0;
        for (UserSettlement plan : plans) {
            for (int index = 0; index < plan.keys().length; index++) {
                if (plan.positions()[index] != null)
                    accountBook.replacePosition(plan.keys()[index], plan.positions()[index]);
            }
            accountBook.replaceBalance(plan.balance());
            accountBook.advanceUserRevision(plan.balance().userId());
            clearing = Math.addExact(clearing, plan.clearing());
        }
        return clearing;
    }

    static void cancelOrdersOnLane(AccountBook accountBook, Collection<CancellationOrder> orders) {
        if (orders == null || orders.isEmpty()) return;
        for (var order : orders) {
            if (!accountBook.currentLaneOwns(order.userId())) continue;
            OrderFundsReservation reservation = accountBook.reservation(order.orderId());
            CoreGuards.rejectStateIf(reservation == null, "settlement reservation is missing");
            accountBook.cancelOrder(order.orderId(), order.userId(), reservation.reservedUnits());
        }
    }

    static long laneMask(LongArrayList[] groups) {
        long mask = 0;
        for (int lane = 0; lane < groups.length; lane++)
            if (!groups[lane].isEmpty()) mask |= 1L << lane;
        return mask;
    }

    static long laneMask(ArrayList<CancellationOrder>[] groups) {
        long mask = 0;
        for (int lane = 0; lane < groups.length; lane++) {
            if (groups[lane] != null && !groups[lane].isEmpty()) mask |= 1L << lane;
        }
        return mask;
    }

    static CoreInstrument requireInstrument(
            AccountBook accountBook, SettleInstrumentCommand command) {
        CoreInstrument instrument = accountBook.instrument(command.instrumentId());
        if (instrument == null) {
            throw new CoreStateRejectedException(
                    "INSTRUMENT_NOT_FOUND", "instrument state is missing");
        }
        return instrument;
    }

    static void validateProgress(
            SystemFunds.LifecycleProgressRuntime progress, SettleInstrumentCommand command) {
        if (progress == null && (command.cursorUserId() != 0 || command.cursorOrderId() != 0)) {
            throw new CoreStateRejectedException(
                    "INVALID_COMMAND", "settlement cursor must start at zero");
        }
        if (progress != null
                && (progress.settlementId() != command.settlementId()
                        || progress.settlementPriceTicks() != command.settlementPriceTicks()
                        || progress.ordersComplete() != (command.cursorOrderId() == 0)
                        || progress.nextCursorOrderId() != command.cursorOrderId()
                        || progress.nextCursorUserId() != command.cursorUserId())) {
            throw new CoreStateRejectedException(
                    "INVALID_COMMAND", "settlement cursor does not match progress");
        }
    }
}
