package com.surprising.aeron.service.treasury;

import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.service.core.change.StateChangeBuffer;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.settlement.TradeSettlementPosting;
import java.util.Arrays;
import org.eclipse.collections.impl.map.mutable.primitive.*;
import org.eclipse.collections.impl.set.mutable.primitive.IntHashSet;

/**
 * 系统资金权威运行时。资产余额由当前账本所有者读写，首次变更保存七列前值供提交核对和回滚。币对结算进度以 volatile
 * 单元发布只读记录，准入可以跨线程读取这些记录。待划转路由由外层既有所有权约束，本类路由方法不另做线程检查。
 */
public final class SystemFunds {
    private final IntLongHashMap feeBalances = new IntLongHashMap();
    private final IntLongHashMap insuranceBalances = new IntLongHashMap();
    private final IntLongHashMap insuranceDeficits = new IntLongHashMap();
    private final IntLongHashMap liquidationFeeBalances = new IntLongHashMap();
    private final IntLongHashMap fundingResidualBalances = new IntLongHashMap();
    private final IntLongHashMap roundingResidualBalances = new IntLongHashMap();
    private final IntLongHashMap clearingPnlBalances = new IntLongHashMap();
    private volatile SettlementStatusCell[] settlementStates = new SettlementStatusCell[8];
    private final StateChangeBuffer<Void> assetChanges = new StateChangeBuffer<>();
    private long[] feeBefore = new long[8];
    private long[] insuranceBefore = new long[8];
    private long[] deficitBefore = new long[8];
    private long[] liquidationFeeBefore = new long[8];
    private long[] fundingResidualBefore = new long[8];
    private long[] roundingResidualBefore = new long[8];
    private long[] clearingPnlBefore = new long[8];
    private final IntHashSet changedFundingSymbols = new IntHashSet();
    private final IntHashSet changedLifecycleSymbols = new IntHashSet();
    private final IntObjectHashMap<FundingState> patchFundingBefore = new IntObjectHashMap<>();
    private final IntObjectHashMap<LifecycleState> patchLifecycleBefore = new IntObjectHashMap<>();
    private volatile Thread owner;
    private boolean orderBatchMutationScope;

    void assertOwner() {
        Thread current = Thread.currentThread();
        if (owner == null) owner = current;
        else if (owner != current)
            throw new IllegalStateException("treasury runtime is bound to another thread");
    }

    public void releaseOwnerForHandoff() {
        assertOwner();
        owner = null;
    }

    public long fee(int assetId) {
        assertOwner();
        return feeBalances.get(assetId);
    }

    public long insurance(int assetId) {
        assertOwner();
        return insuranceBalances.get(assetId);
    }

    public long insuranceDeficit(int assetId) {
        assertOwner();
        return insuranceDeficits.get(assetId);
    }

    public long liquidationFee(int assetId) {
        assertOwner();
        return liquidationFeeBalances.get(assetId);
    }

    public long fundingResidual(int assetId) {
        assertOwner();
        return fundingResidualBalances.get(assetId);
    }

    public long roundingResidual(int assetId) {
        assertOwner();
        return roundingResidualBalances.get(assetId);
    }

    public long clearingPnl(int assetId) {
        assertOwner();
        return clearingPnlBalances.get(assetId);
    }

    public long fundingSettlement(int symbolId) {
        return settlementStatus(symbolId).fundingSettlementId();
    }

    public FundingProgressRuntime fundingProgress(int symbolId) {
        return settlementStatus(symbolId).fundingProgress();
    }

    public long lifecycleSettlement(int symbolId) {
        return settlementStatus(symbolId).lifecycleSettlementId();
    }

    public LifecycleProgressRuntime lifecycleProgress(int symbolId) {
        return settlementStatus(symbolId).lifecycleProgress();
    }

    public void beginOrderBatchMutationScope() {
        assertOwner();
        CoreGuards.rejectStateIf(
                orderBatchMutationScope, "Treasury order batch scope is already active");
        orderBatchMutationScope = true;
    }

    public void endOrderBatchMutationScope() {
        assertOwner();
        orderBatchMutationScope = false;
    }

    private void rejectNonAssetOrderBatchMutation(String domain) {
        CoreGuards.rejectStateIf(orderBatchMutationScope, "order batch cannot mutate " + domain);
    }

    public int assetLedgerEntryCount() {
        assertOwner();
        return Math.addExact(
                Math.addExact(
                        Math.addExact(feeBalances.size(), insuranceBalances.size()),
                        Math.addExact(insuranceDeficits.size(), liquidationFeeBalances.size())),
                Math.addExact(
                        Math.addExact(
                                fundingResidualBalances.size(), roundingResidualBalances.size()),
                        clearingPnlBalances.size()));
    }

    public void setFee(int assetId, long units) {
        assertOwner();
        captureAssetBefore(assetId);
        setSigned(feeBalances, assetId, units);
    }

    public void setInsurance(int assetId, long units, long deficit) {
        assertOwner();
        captureAssetBefore(assetId);
        setSigned(insuranceBalances, assetId, units);
        setSigned(insuranceDeficits, assetId, deficit);
    }

    public void adjustInsurance(int assetId, long deltaUnits) {
        assertOwner();
        long units = Math.addExact(insurance(assetId), deltaUnits);
        captureAssetBefore(assetId);
        setSigned(insuranceBalances, assetId, units);
    }

    public void setLiquidationFee(int assetId, long units) {
        assertOwner();
        captureAssetBefore(assetId);
        setSigned(liquidationFeeBalances, assetId, units);
    }

    public void setFundingResidual(int assetId, long units) {
        assertOwner();
        captureAssetBefore(assetId);
        setSigned(fundingResidualBalances, assetId, units);
    }

    public void setRoundingResidual(int assetId, long units) {
        assertOwner();
        captureAssetBefore(assetId);
        setSigned(roundingResidualBalances, assetId, units);
    }

    public void setClearingPnl(int assetId, long units) {
        assertOwner();
        captureAssetBefore(assetId);
        setSigned(clearingPnlBalances, assetId, units);
    }

    public void setFundingSettlement(int symbolId, long settlementId) {
        assertOwner();
        rejectNonAssetOrderBatchMutation("Treasury funding state");
        CoreGuards.rejectIf(
                symbolId < 0 || settlementId <= 0, "invalid runtime funding settlement");
        captureFundingBefore(symbolId);
        SettlementStatus previous = settlementStatus(symbolId);
        publishSettlementStatus(
                symbolId,
                new SettlementStatus(
                        settlementId,
                        null,
                        previous.lifecycleSettlementId(),
                        previous.lifecycleProgress()));
        changedFundingSymbols.add(symbolId);
    }

    public void setFundingProgress(int symbolId, FundingProgressRuntime progress) {
        assertOwner();
        rejectNonAssetOrderBatchMutation("Treasury funding state");
        CoreGuards.rejectIf(symbolId < 0 || progress == null, "invalid runtime funding progress");
        captureFundingBefore(symbolId);
        SettlementStatus previous = settlementStatus(symbolId);
        publishSettlementStatus(
                symbolId,
                new SettlementStatus(
                        previous.fundingSettlementId(),
                        progress,
                        previous.lifecycleSettlementId(),
                        previous.lifecycleProgress()));
        changedFundingSymbols.add(symbolId);
    }

    public void setLifecycleSettlement(int symbolId, long settlementId) {
        assertOwner();
        rejectNonAssetOrderBatchMutation("Treasury lifecycle state");
        CoreGuards.rejectIf(symbolId < 0 || settlementId <= 0, "invalid lifecycle settlement");
        captureLifecycleBefore(symbolId);
        SettlementStatus previous = settlementStatus(symbolId);
        publishSettlementStatus(
                symbolId,
                new SettlementStatus(
                        previous.fundingSettlementId(),
                        previous.fundingProgress(),
                        settlementId,
                        null));
        changedLifecycleSymbols.add(symbolId);
    }

    public void setLifecycleProgress(int symbolId, LifecycleProgressRuntime progress) {
        assertOwner();
        rejectNonAssetOrderBatchMutation("Treasury lifecycle state");
        CoreGuards.rejectIf(symbolId < 0 || progress == null, "invalid lifecycle progress");
        captureLifecycleBefore(symbolId);
        SettlementStatus previous = settlementStatus(symbolId);
        publishSettlementStatus(
                symbolId,
                new SettlementStatus(
                        previous.fundingSettlementId(),
                        previous.fundingProgress(),
                        previous.lifecycleSettlementId(),
                        progress));
        changedLifecycleSymbols.add(symbolId);
    }

    public boolean hasChangedValues() {
        assertOwner();
        return !assetChanges.isEmpty()
                || !changedFundingSymbols.isEmpty()
                || !changedLifecycleSymbols.isEmpty();
    }

    public void clearChangedKeys() {
        assertOwner();
        assetChanges.clear();
        if (!changedFundingSymbols.isEmpty()) changedFundingSymbols.clear();
        if (!changedLifecycleSymbols.isEmpty()) changedLifecycleSymbols.clear();
        if (!patchFundingBefore.isEmpty()) patchFundingBefore.clear();
        if (!patchLifecycleBefore.isEmpty()) patchLifecycleBefore.clear();
    }

    public void appendFundsDelta(FundsTotal accumulator) {
        assertOwner();
        CoreGuards.rejectIf(accumulator == null, "funds accumulator is required");
        for (int index = 0; index < assetChanges.size(); index++) {
            int assetId = (int) assetChanges.keyAt(index);
            accumulator.add(
                    assetId,
                    TradeSettlementPosting.OwnerKind.TREASURY,
                    0,
                    TradeSettlementPosting.Subledger.FEE,
                    Math.subtractExact(feeBalances.get(assetId), feeBefore[index]));
            accumulator.add(
                    assetId,
                    TradeSettlementPosting.OwnerKind.TREASURY,
                    0,
                    TradeSettlementPosting.Subledger.INSURANCE,
                    Math.subtractExact(insuranceBalances.get(assetId), insuranceBefore[index]));
            accumulator.add(
                    assetId,
                    TradeSettlementPosting.OwnerKind.TREASURY,
                    0,
                    TradeSettlementPosting.Subledger.DEFICIT,
                    Math.negateExact(
                            Math.subtractExact(
                                    insuranceDeficits.get(assetId), deficitBefore[index])));
            accumulator.add(
                    assetId,
                    TradeSettlementPosting.OwnerKind.TREASURY,
                    0,
                    TradeSettlementPosting.Subledger.LIQUIDATION_FEE,
                    Math.subtractExact(
                            liquidationFeeBalances.get(assetId), liquidationFeeBefore[index]));
            accumulator.add(
                    assetId,
                    TradeSettlementPosting.OwnerKind.TREASURY,
                    0,
                    TradeSettlementPosting.Subledger.FUNDING_RESIDUAL,
                    Math.subtractExact(
                            fundingResidualBalances.get(assetId), fundingResidualBefore[index]));
            accumulator.add(
                    assetId,
                    TradeSettlementPosting.OwnerKind.TREASURY,
                    0,
                    TradeSettlementPosting.Subledger.ROUNDING_RESIDUAL,
                    Math.subtractExact(
                            roundingResidualBalances.get(assetId), roundingResidualBefore[index]));
            accumulator.add(
                    assetId,
                    TradeSettlementPosting.OwnerKind.TREASURY,
                    0,
                    TradeSettlementPosting.Subledger.CLEARING_PNL,
                    Math.subtractExact(clearingPnlBalances.get(assetId), clearingPnlBefore[index]));
        }
    }

    FundingState patchFundingBefore(int symbolId) {
        assertOwner();
        return patchFundingBefore.get(symbolId);
    }

    LifecycleState patchLifecycleBefore(int symbolId) {
        assertOwner();
        return patchLifecycleBefore.get(symbolId);
    }

    public void rollbackChangedValues() {
        assertOwner();
        for (int index = 0; index < assetChanges.size(); index++) {
            int assetId = (int) assetChanges.keyAt(index);
            restoreSigned(feeBalances, assetId, feeBefore[index]);
            restoreSigned(insuranceBalances, assetId, insuranceBefore[index]);
            restoreSigned(insuranceDeficits, assetId, deficitBefore[index]);
            restoreSigned(liquidationFeeBalances, assetId, liquidationFeeBefore[index]);
            restoreSigned(fundingResidualBalances, assetId, fundingResidualBefore[index]);
            restoreSigned(roundingResidualBalances, assetId, roundingResidualBefore[index]);
            restoreSigned(clearingPnlBalances, assetId, clearingPnlBefore[index]);
        }
        var fundingSymbols = changedFundingSymbols.intIterator();
        while (fundingSymbols.hasNext()) {
            int symbolId = fundingSymbols.next();
            FundingState before = patchFundingBefore.get(symbolId);
            SettlementStatus current = settlementStatus(symbolId);
            publishSettlementStatus(
                    symbolId,
                    new SettlementStatus(
                            before == null ? 0 : before.settlementId(),
                            before == null ? null : before.progress(),
                            current.lifecycleSettlementId(),
                            current.lifecycleProgress()));
        }
        var lifecycleSymbols = changedLifecycleSymbols.intIterator();
        while (lifecycleSymbols.hasNext()) {
            int symbolId = lifecycleSymbols.next();
            LifecycleState before = patchLifecycleBefore.get(symbolId);
            SettlementStatus current = settlementStatus(symbolId);
            publishSettlementStatus(
                    symbolId,
                    new SettlementStatus(
                            current.fundingSettlementId(),
                            current.fundingProgress(),
                            before == null ? 0 : before.settlementId(),
                            before == null ? null : before.progress()));
        }
        clearChangedKeys();
    }

    public IntLongHashMap feeBalances() {
        assertOwner();
        return feeBalances;
    }

    public IntLongHashMap insuranceBalances() {
        assertOwner();
        return insuranceBalances;
    }

    public IntLongHashMap insuranceDeficits() {
        assertOwner();
        return insuranceDeficits;
    }

    public IntLongHashMap liquidationFeeBalances() {
        assertOwner();
        return liquidationFeeBalances;
    }

    public IntLongHashMap fundingResidualBalances() {
        assertOwner();
        return fundingResidualBalances;
    }

    public IntLongHashMap roundingResidualBalances() {
        assertOwner();
        return roundingResidualBalances;
    }

    public IntLongHashMap clearingPnlBalances() {
        assertOwner();
        return clearingPnlBalances;
    }

    public IntLongHashMap fundingSettlements() {
        assertOwner();
        IntLongHashMap result = new IntLongHashMap();
        SettlementStatusCell[] states = settlementStates;
        for (int symbolId = 0; symbolId < states.length; symbolId++) {
            SettlementStatusCell cell = states[symbolId];
            if (cell != null && cell.value.fundingSettlementId() != 0)
                result.put(symbolId, cell.value.fundingSettlementId());
        }
        return result;
    }

    public IntObjectHashMap<FundingProgressRuntime> fundingProgresses() {
        assertOwner();
        IntObjectHashMap<FundingProgressRuntime> result = new IntObjectHashMap<>();
        SettlementStatusCell[] states = settlementStates;
        for (int symbolId = 0; symbolId < states.length; symbolId++) {
            SettlementStatusCell cell = states[symbolId];
            if (cell != null && cell.value.fundingProgress() != null)
                result.put(symbolId, cell.value.fundingProgress());
        }
        return result;
    }

    public IntLongHashMap lifecycleSettlements() {
        assertOwner();
        IntLongHashMap result = new IntLongHashMap();
        SettlementStatusCell[] states = settlementStates;
        for (int symbolId = 0; symbolId < states.length; symbolId++) {
            SettlementStatusCell cell = states[symbolId];
            if (cell != null && cell.value.lifecycleSettlementId() != 0)
                result.put(symbolId, cell.value.lifecycleSettlementId());
        }
        return result;
    }

    public IntObjectHashMap<LifecycleProgressRuntime> lifecycleProgresses() {
        assertOwner();
        IntObjectHashMap<LifecycleProgressRuntime> result = new IntObjectHashMap<>();
        SettlementStatusCell[] states = settlementStates;
        for (int symbolId = 0; symbolId < states.length; symbolId++) {
            SettlementStatusCell cell = states[symbolId];
            if (cell != null && cell.value.lifecycleProgress() != null)
                result.put(symbolId, cell.value.lifecycleProgress());
        }
        return result;
    }

    public SettlementStatus settlementStatus(int symbolId) {
        SettlementStatusCell[] states = settlementStates;
        if (symbolId < 0 || symbolId >= states.length) return SettlementStatus.EMPTY;
        SettlementStatusCell cell = states[symbolId];
        return cell == null ? SettlementStatus.EMPTY : cell.value;
    }

    private void publishSettlementStatus(int symbolId, SettlementStatus value) {
        SettlementStatusCell[] states = settlementStates;
        if (symbolId >= states.length) {
            int capacity =
                    Math.max(Math.addExact(symbolId, 1), Math.multiplyExact(states.length, 2));
            states = Arrays.copyOf(states, capacity);
        }
        SettlementStatusCell cell = states[symbolId];
        if (cell == null) {
            cell = new SettlementStatusCell();
            states[symbolId] = cell;
            // 新单元需要通过 volatile 数组引用发布，即使本次没有扩容也一样。
            settlementStates = states;
        }
        cell.value = value;
    }

    /** 按币对长期保留的结算发布单元，volatile 字段指向只读记录，旧数组读者与新数组读者共享同一单元。 */
    private static final class SettlementStatusCell {
        private volatile SettlementStatus value = SettlementStatus.EMPTY;
    }

    /** 一份币对资金费及生命周期已完成编号与进行中进度的只读记录，账本替换发布，准入只读取。 */
    public record SettlementStatus(
            long fundingSettlementId,
            FundingProgressRuntime fundingProgress,
            long lifecycleSettlementId,
            LifecycleProgressRuntime lifecycleProgress) {
        private static final SettlementStatus EMPTY = new SettlementStatus(0, null, 0, null);

        public boolean lifecycleSettled() {
            return lifecycleSettlementId != 0;
        }

        public boolean fundingInProgress() {
            return fundingProgress != null;
        }
    }

    private static void setSigned(IntLongHashMap balances, int assetId, long units) {
        CoreGuards.rejectIf(assetId < 0, "invalid treasury asset");
        if (units == 0) balances.remove(assetId);
        else balances.put(assetId, units);
    }

    private static void restoreSigned(IntLongHashMap values, int key, long value) {
        if (value == 0) values.remove(key);
        else values.put(key, value);
    }

    private void captureAssetBefore(int assetId) {
        CoreGuards.rejectIf(assetId < 0, "invalid treasury asset");
        if (assetChanges.containsKey(assetId)) return;
        if (assetChanges.size() == feeBefore.length) {
            int capacity = Math.multiplyExact(feeBefore.length, 2);
            feeBefore = Arrays.copyOf(feeBefore, capacity);
            insuranceBefore = Arrays.copyOf(insuranceBefore, capacity);
            deficitBefore = Arrays.copyOf(deficitBefore, capacity);
            liquidationFeeBefore = Arrays.copyOf(liquidationFeeBefore, capacity);
            fundingResidualBefore = Arrays.copyOf(fundingResidualBefore, capacity);
            roundingResidualBefore = Arrays.copyOf(roundingResidualBefore, capacity);
            clearingPnlBefore = Arrays.copyOf(clearingPnlBefore, capacity);
        }
        int index = assetChanges.put(assetId, null);
        feeBefore[index] = feeBalances.get(assetId);
        insuranceBefore[index] = insuranceBalances.get(assetId);
        deficitBefore[index] = insuranceDeficits.get(assetId);
        liquidationFeeBefore[index] = liquidationFeeBalances.get(assetId);
        fundingResidualBefore[index] = fundingResidualBalances.get(assetId);
        roundingResidualBefore[index] = roundingResidualBalances.get(assetId);
        clearingPnlBefore[index] = clearingPnlBalances.get(assetId);
    }

    private void captureFundingBefore(int symbolId) {
        if (changedFundingSymbols.contains(symbolId)) return;
        SettlementStatus current = settlementStatus(symbolId);
        long settlementId = current.fundingSettlementId();
        FundingProgressRuntime progress = current.fundingProgress();
        if (settlementId != 0 || progress != null) {
            patchFundingBefore.put(symbolId, new FundingState(settlementId, progress));
        }
    }

    private void captureLifecycleBefore(int symbolId) {
        if (changedLifecycleSymbols.contains(symbolId)) return;
        SettlementStatus current = settlementStatus(symbolId);
        long settlementId = current.lifecycleSettlementId();
        LifecycleProgressRuntime progress = current.lifecycleProgress();
        if (settlementId != 0 || progress != null) {
            patchLifecycleBefore.put(symbolId, new LifecycleState(settlementId, progress));
        }
    }

    /** 当前控制范围首次修改前的资金费完成编号及可空分页进度。 */
    record FundingState(long settlementId, FundingProgressRuntime progress) {}

    /** 当前控制范围首次修改前的生命周期完成编号及可空分页进度。 */
    record LifecycleState(long settlementId, LifecycleProgressRuntime progress) {}

    /** 资金费续页的固定费率、用户游标和计算价格。 */
    public record FundingProgressRuntime(
            long settlementId,
            CoreInstrument instrument,
            long fundingRatePpm,
            long nextCursorUserId,
            long markPriceTicks) {
        public FundingProgressRuntime {
            CoreGuards.rejectIf(
                    settlementId <= 0
                            || instrument == null
                            || Math.absExact(fundingRatePpm) > 1_000_000
                            || nextCursorUserId < 0
                            || markPriceTicks <= 0,
                    "invalid funding progress");
        }
    }

    /** 到期结算的固定价格、撤单/用户游标及本页保险需求。 */
    public record LifecycleProgressRuntime(
            long settlementId,
            long settlementPriceTicks,
            boolean ordersComplete,
            long nextCursorOrderId,
            long nextCursorUserId,
            long requiredInsuranceUnits) {
        public LifecycleProgressRuntime {
            if (settlementId <= 0
                    || settlementPriceTicks < 0
                    || requiredInsuranceUnits < 0
                    || requiredInsuranceUnits > 0 && !ordersComplete
                    || nextCursorOrderId < 0
                    || nextCursorUserId < 0
                    || (!ordersComplete && nextCursorUserId != 0)
                    || (ordersComplete && nextCursorOrderId != 0)) {
                throw new IllegalArgumentException("invalid lifecycle progress");
            }
        }
    }

    public static final int MAX_PENDING_TRANSFERS = 131_072;
    private final java.util.NavigableMap<Long, Long> pendingTransferUsers =
            new java.util.TreeMap<>();
    private long pendingTransferQueryAfterId;

    public boolean hasPendingTransferCapacity() {
        return pendingTransferUsers.size() < MAX_PENDING_TRANSFERS;
    }

    public long pendingTransferUser(long transferId) {
        return pendingTransferUsers.getOrDefault(transferId, 0L);
    }

    public void registerPendingTransferRoute(long id, long userId) {
        CoreGuards.rejectStateIf(
                !hasPendingTransferCapacity()
                        || pendingTransferUsers.putIfAbsent(id, userId) != null,
                "completed transfer route was not reserved");
    }

    public void completePendingTransferRoute(long id, long userId) {
        Long previous = pendingTransferUsers.get(id);
        CoreGuards.rejectStateIf(
                previous != null && previous != userId, "transfer route owner changed");
        pendingTransferUsers.remove(id);
    }

    /** 一次待划转查询返回的编号、用户数组及 Lane 位图。 */
    public record PendingTransferRoutes(long[] ids, long[] users, long laneMask) {}

    public PendingTransferRoutes pendingTransferRoutes(
            int limit, java.util.function.LongUnaryOperator laneMaskProvider) {
        CoreGuards.rejectIf(
                limit <= 0
                        || limit
                                > com.surprising.aeron.protocol.CorePendingTransferCodec
                                        .MAX_RESULTS,
                "invalid pending transfer limit");
        var tail = pendingTransferUsers.tailMap(pendingTransferQueryAfterId, false);
        if (tail.isEmpty()) tail = pendingTransferUsers;
        int count = Math.min(limit, pendingTransferUsers.size());
        long[] ids = new long[count], users = new long[count];
        long laneMask = 0;
        int index = 0;
        for (var entry : tail.entrySet()) {
            if (index == count) break;
            ids[index] = entry.getKey();
            users[index] = entry.getValue();
            if (laneMaskProvider != null)
                laneMask |= laneMaskProvider.applyAsLong(entry.getValue());
            index++;
        }
        if (index != count) {
            ids = java.util.Arrays.copyOf(ids, index);
            users = java.util.Arrays.copyOf(users, index);
        }
        return new PendingTransferRoutes(ids, users, laneMask);
    }

    public void completePendingTransferPage(long lastId) {
        pendingTransferQueryAfterId = lastId;
    }

    public void clearPendingTransfers() {
        pendingTransferUsers.clear();
        pendingTransferQueryAfterId = 0;
    }

    public void restorePendingTransferRoute(long id, long userId) {
        pendingTransferUsers.put(id, userId);
    }
}
