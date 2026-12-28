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
            implements java.util.function.Supplier<Object> {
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
        private final LongArrayList users = new LongArrayList();
        private Phase phase;
        private List<UserSettlement> prepared;
        private CoreSettlementProgressView result;
        private FinancialPhase financialPhase;
        private boolean budgetSufficient;
        private long requiredInsurance, nextOrderCursor;
        private long clawbackTotal, totalClawbackCapacity;
        private long clearing, totalSettlementFees;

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
            this.phase = Phase.DONE;
            this.result = result;
        }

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
            this.command = command;
            this.instrument = instrument;
            this.kernel = kernel;
            this.symbolId = symbolId;
            this.assetId = assetId;
            this.selectedOrders = selectedOrders;
            this.moreOrders = moreOrders;
            this.userPage = null;
            this.indexedUserIds = indexedUserIds;
            users.clear();
            for (CancellationOrder order : selectedOrders)
                if (order != null) AccountBook.requireUserId(order.userId());
            prepared = null;
            clearing = 0;
            totalSettlementFees = 0;
            budgetSufficient = false;
            requiredInsurance = nextOrderCursor = 0;
            clawbackTotal = totalClawbackCapacity = 0;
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
            for (long user : selectedUserIds) {
                AccountBook.requireUserId(user);
                users.add(user);
            }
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
            indexedUserIds = null;
            users.clear();
            prepared = null;
            clawbackTotal = totalClawbackCapacity = 0;
            totalSettlementFees = 0;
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
            users.clear();
            prepared = null;
            clawbackTotal = totalClawbackCapacity = 0;
            totalSettlementFees = 0;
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
                    accountBook.dispatchControl(this);
                    return false;
                }
                case CANCEL_WAIT -> {
                    if (!selectedOrders.isEmpty() && !accountBook.pollControl()) return false;
                    if (moreOrders) {
                        nextOrderCursor =
                                selectedOrders.isEmpty()
                                        ? command.cursorOrderId()
                                        : selectedOrders.getLast().orderId();
                        financialPhase = FinancialPhase.ORDER_PROGRESS;
                        phase = Phase.FINAL_WAIT;
                        return false;
                    }
                    if (users.isEmpty()) {
                        financialPhase = FinancialPhase.FINAL;
                        phase = Phase.FINAL_WAIT;
                        return false;
                    }
                    phase = Phase.PREPARE_WAIT;
                    accountBook.dispatchControl(this);
                    return false;
                }
                case PREPARE_WAIT -> {
                    if (!accountBook.pollControl()) return false;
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
                    accountBook.dispatchControl(this);
                    return false;
                }
                case APPLY_WAIT -> {
                    if (!accountBook.pollControl()) return false;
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
        public Object get() {
            switch (phase) {
                case CANCEL_WAIT -> cancelOrdersOnLane(accountBook, selectedOrders);
                case PREPARE_WAIT ->
                        prepared =
                                prepareLane(
                                        accountBook,
                                        instrument,
                                        kernel,
                                        command,
                                        users,
                                        symbolId,
                                        assetId);
                case APPLY_WAIT -> {
                    clearing =
                            applyLane(
                                    accountBook, prepared, clawbackTotal, totalClawbackCapacity);
                    totalSettlementFees = 0;
                    if (prepared != null) {
                        for (UserSettlement plan : prepared) {
                            totalSettlementFees =
                                    Math.addExact(totalSettlementFees, plan.settlementFee());
                        }
                    }
                }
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
                totalClawbackCapacity = 0;
                clawbackTotal = 0;
                if (prepared != null) {
                    for (UserSettlement plan : prepared) {
                        requiredInsurance = Math.addExact(requiredInsurance, plan.insurance());
                        totalClawbackCapacity =
                                Math.addExact(totalClawbackCapacity, plan.clawbackCap());
                    }
                }
                long availableInsurance = ledger.insurance(assetId);
                if (requiredInsurance <= availableInsurance) {
                    budgetSufficient = true;
                    if (requiredInsurance != 0) {
                        ledger.setInsurance(
                                assetId,
                                Math.subtractExact(availableInsurance, requiredInsurance),
                                ledger.insuranceDeficit(assetId));
                    }
                } else {
                    long shortfall = Math.subtractExact(requiredInsurance, availableInsurance);
                    if (totalClawbackCapacity >= shortfall) {
                        // 保险基金不足时启用到期穿仓分摊（Socialized Loss / Clawback）：
                        // 先耗尽可用保险基金，再按盈利占比从本页盈利对手盘扣减剩余缺口，确保合约不卡死且资金严格守恒。
                        budgetSufficient = true;
                        clawbackTotal = shortfall;
                        if (availableInsurance != 0) {
                            ledger.setInsurance(assetId, 0L, ledger.insuranceDeficit(assetId));
                        }
                    } else {
                        budgetSufficient = false;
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
                    }
                }
                return;
            }
            if (prepared != null && !prepared.isEmpty()) {
                ledger.setClearingPnl(
                        assetId, Math.addExact(ledger.clearingPnl(assetId), clearing));
                if (totalSettlementFees != 0) {
                    ledger.setFee(assetId, Math.addExact(ledger.fee(assetId), totalSettlementFees));
                }
            }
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
            long insurance,
            long clawbackCap,
            long settlementFee) {}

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
            long crossPnl = 0, crossMargin = 0, totalPnl = 0, insurance = 0, grossFee = 0;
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
                grossFee =
                        Math.addExact(
                                grossFee,
                                computeExpirySettlementFee(
                                        instrument,
                                        Math.absExact(position.signedQuantitySteps()),
                                        command.settlementPriceTicks(),
                                        pnl));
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
            if (equity < 0) {
                long remainingDeficit = Math.negateExact(equity);
                // 全仓到期穿仓时，先按确定性顺序扣减同结算资产下其他未到期全仓持仓的冻结保证金，
                // 避免用户仍有其他全仓抵押时直接由保险基金买单。
                long[] allUserKeys = accountBook.positionKeysForUser(userId);
                Arrays.sort(allUserKeys);
                for (long otherKey : allUserKeys) {
                    if (remainingDeficit <= 0) break;
                    Position other = accountBook.position(otherKey);
                    if (other == null
                            || other.symbolId() == symbolId
                            || other.assetId() != assetId
                            || other.marginMode() != CoreMarginMode.CROSS
                            || other.signedQuantitySteps() == 0
                            || other.positionMarginUnits() <= 0) {
                        continue;
                    }
                    long draw = Math.min(other.positionMarginUnits(), remainingDeficit);
                    locked = Math.subtractExact(locked, draw);
                    remainingDeficit = Math.subtractExact(remainingDeficit, draw);
                    if (index == keys.length) {
                        int newLen = Math.multiplyExact(keys.length, 2);
                        keys = Arrays.copyOf(keys, newLen);
                        positions = Arrays.copyOf(positions, newLen);
                    }
                    keys[index] = otherKey;
                    positions[index++] =
                            new Position(
                                    other.userId(),
                                    other.symbolId(),
                                    other.assetId(),
                                    other.marginMode(),
                                    other.positionSide(),
                                    other.instrument(),
                                    other.signedQuantitySteps(),
                                    other.entryPriceTicks(),
                                    other.entryValueTicks(),
                                    other.realizedPnlUnits(),
                                    Math.subtractExact(other.positionMarginUnits(), draw));
                }
                if (remainingDeficit > 0) {
                    insurance = Math.addExact(insurance, remainingDeficit);
                }
            }
            Math.incrementExact(accountBook.user(userId).revision());
            long equityAvailable = Math.max(0, equity);
            long collectedFee = Math.min(grossFee, equityAvailable);
            long nextAvailable = Math.subtractExact(equityAvailable, collectedFee);
            long clawbackCap =
                    totalPnl > 0
                            ? Math.min(Math.max(0L, Math.subtractExact(totalPnl, collectedFee)), nextAvailable)
                            : 0L;
            plans.add(
                    new UserSettlement(
                            new AccountBalance(userId, assetId, nextAvailable, locked),
                            keys,
                            positions,
                            Math.negateExact(totalPnl),
                            insurance,
                            clawbackCap,
                            collectedFee));
        }
        return plans;
    }

    /** 计算交割/期权到期交割或行权手续费；虚值/平值期权（pnl==0）免收，实值期权按行权收益 12.5% 封顶。 */
    private static long computeExpirySettlementFee(
            CoreInstrument instrument, long absQuantitySteps, long settlementPriceTicks, long pnl) {
        long feeRatePpm = instrument.takerFeeRatePpm();
        if (feeRatePpm <= 0 || absQuantitySteps <= 0 || settlementPriceTicks <= 0) {
            return 0L;
        }
        if (instrument.contractType().isOption()) {
            if (pnl == 0) return 0L;
            long absPnl = Math.absExact(pnl);
            long rawFee;
            if (instrument.isInverseOption()) {
                long coinNotional =
                        com.surprising.aeron.support.math.OptionContractMath
                                .inverseCoinNotionalUnits(instrument, absQuantitySteps);
                rawFee =
                        java.math.BigInteger.valueOf(coinNotional)
                                .multiply(java.math.BigInteger.valueOf(feeRatePpm))
                                .add(java.math.BigInteger.valueOf(999_999L))
                                .divide(java.math.BigInteger.valueOf(1_000_000L))
                                .longValueExact();
            } else {
                rawFee =
                        Math.absExact(
                                com.surprising.aeron.support.math.CoreContractMath.feeDeltaUnits(
                                        instrument,
                                        settlementPriceTicks,
                                        absQuantitySteps,
                                        feeRatePpm));
            }
            long cap =
                    Math.min(
                            absPnl,
                            java.math.BigInteger.valueOf(absPnl)
                                    .multiply(
                                            java.math.BigInteger.valueOf(
                                                    com.surprising.aeron.support.math
                                                            .OptionContractMath
                                                            .DEFAULT_OPTION_FEE_PREMIUM_CAP_PPM))
                                    .add(java.math.BigInteger.valueOf(999_999L))
                                    .divide(java.math.BigInteger.valueOf(1_000_000L))
                                    .longValueExact());
            return Math.min(rawFee, cap);
        }
        return Math.absExact(
                com.surprising.aeron.support.math.CoreContractMath.feeDeltaUnits(
                        instrument, settlementPriceTicks, absQuantitySteps, feeRatePpm));
    }

    static long applyLane(
            AccountBook accountBook,
            List<UserSettlement> plans,
            long clawbackTotal,
            long totalClawbackCapacity) {
        long[] clawbacks =
                clawbackTotal > 0
                        ? allocateClawback(plans, clawbackTotal, totalClawbackCapacity)
                        : null;
        long clearing = 0;
        for (int planIndex = 0; planIndex < plans.size(); planIndex++) {
            UserSettlement plan = plans.get(planIndex);
            for (int index = 0; index < plan.keys().length; index++) {
                if (plan.positions()[index] != null)
                    accountBook.replacePosition(plan.keys()[index], plan.positions()[index]);
            }
            AccountBalance balance = plan.balance();
            long clawback = clawbacks == null ? 0L : clawbacks[planIndex];
            if (clawback > 0) {
                balance =
                        new AccountBalance(
                                balance.userId(),
                                balance.assetId(),
                                Math.subtractExact(balance.availableUnits(), clawback),
                                balance.lockedUnits());
            }
            accountBook.replaceBalance(balance);
            accountBook.advanceUserRevision(balance.userId());
            clearing = Math.addExact(clearing, plan.clearing());
        }
        return clearing;
    }

    /**
     * 确定性最大余数法（Hamilton Method）按盈利能力比例分摊到期穿仓缺口：
     * 不使用浮点运算，严格满足 sum(clawback) == clawbackTotal 且 0 <= clawback[i] <= clawbackCap[i]。
     */
    private static long[] allocateClawback(
            List<UserSettlement> plans, long clawbackTotal, long totalClawbackCapacity) {
        CoreGuards.rejectStateIf(
                clawbackTotal <= 0 || totalClawbackCapacity < clawbackTotal,
                "invalid expiry clawback allocation");
        int n = plans.size();
        long[] shares = new long[n];
        java.math.BigInteger[] remainders = new java.math.BigInteger[n];
        java.math.BigInteger totalBi = java.math.BigInteger.valueOf(clawbackTotal);
        java.math.BigInteger capacityBi = java.math.BigInteger.valueOf(totalClawbackCapacity);
        long assigned = 0;
        for (int i = 0; i < n; i++) {
            long cap = plans.get(i).clawbackCap();
            if (cap <= 0) continue;
            java.math.BigInteger[] qr =
                    totalBi.multiply(java.math.BigInteger.valueOf(cap))
                            .divideAndRemainder(capacityBi);
            long base = Math.min(cap, qr[0].longValueExact());
            shares[i] = base;
            remainders[i] = qr[1];
            assigned = Math.addExact(assigned, base);
        }
        long remaining = Math.subtractExact(clawbackTotal, assigned);
        if (remaining > 0) {
            Integer[] order = new Integer[n];
            int eligible = 0;
            for (int i = 0; i < n; i++) {
                if (plans.get(i).clawbackCap() > shares[i]) {
                    order[eligible++] = i;
                }
            }
            Arrays.sort(
                    order,
                    0,
                    eligible,
                    (a, b) -> {
                        int cmp = remainders[b].compareTo(remainders[a]);
                        if (cmp != 0) return cmp;
                        return Long.compare(
                                plans.get(a).balance().userId(), plans.get(b).balance().userId());
                    });
            for (int k = 0; k < eligible && remaining > 0; k++) {
                int idx = order[k];
                shares[idx] = Math.incrementExact(shares[idx]);
                remaining--;
            }
        }
        CoreGuards.rejectStateIf(remaining != 0, "expiry clawback remainder was not allocated");
        return shares;
    }

    static void cancelOrdersOnLane(AccountBook accountBook, Collection<CancellationOrder> orders) {
        if (orders == null || orders.isEmpty()) return;
        for (var order : orders) {
            if (order == null) continue;
            OrderFundsReservation reservation = accountBook.reservation(order.orderId());
            CoreGuards.rejectStateIf(reservation == null, "settlement reservation is missing");
            accountBook.cancelOrder(order.orderId(), order.userId(), reservation.reservedUnits());
        }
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
