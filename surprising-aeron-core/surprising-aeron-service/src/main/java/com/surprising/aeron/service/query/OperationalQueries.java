package com.surprising.aeron.service.query;

import com.surprising.aeron.model.CoreAlgoOrderState;
import com.surprising.aeron.model.CoreStateModels.*;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.core.*;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.treasury.SystemFunds;
import java.util.*;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/** 账本资产、资金费及到期结算进度、条件单、算法母单和定时撤单的查询视图组装。 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class OperationalQueries {
    public static final int MAX_QUERY_ENTITIES = 10_000;
    public static final int MAX_INDEX_SCAN = 16_384;

    public static List<CoreTreasuryAssetView> systemFundsAssets(
            AccountBook accountBook, IdIndex identities) {
        return accountBook.queryLedgerAtRest(ledger -> systemFundsAssets(ledger, identities));
    }

    public static List<CoreTreasuryAssetView> systemFundsAssets(
            SystemFunds systemFunds, IdIndex identities) {
        if (systemFunds.assetLedgerEntryCount() > MAX_QUERY_ENTITIES)
            throw new QueryTooLargeException();
        var ids = new org.eclipse.collections.impl.set.mutable.primitive.IntHashSet();
        ids.addAll(systemFunds.feeBalances().keySet());
        ids.addAll(systemFunds.insuranceBalances().keySet());
        ids.addAll(systemFunds.insuranceDeficits().keySet());
        ids.addAll(systemFunds.liquidationFeeBalances().keySet());
        ids.addAll(systemFunds.fundingResidualBalances().keySet());
        ids.addAll(systemFunds.roundingResidualBalances().keySet());
        ids.addAll(systemFunds.clearingPnlBalances().keySet());
        if (ids.size() > MAX_QUERY_ENTITIES) throw new QueryTooLargeException();
        int[] sorted = ids.toArray();
        Arrays.sort(sorted);
        ArrayList<CoreTreasuryAssetView> views = new ArrayList<>(sorted.length);
        for (int assetId : sorted) {
            views.add(
                    new CoreTreasuryAssetView(
                            identities.asset(assetId),
                            systemFunds.fee(assetId),
                            systemFunds.insurance(assetId),
                            systemFunds.insuranceDeficit(assetId),
                            systemFunds.liquidationFee(assetId),
                            systemFunds.fundingResidual(assetId),
                            systemFunds.roundingResidual(assetId),
                            systemFunds.clearingPnl(assetId)));
        }
        views.sort(Comparator.comparing(CoreTreasuryAssetView::asset));
        return List.copyOf(views);
    }

    public static CoreFundingProgressView fundingProgress(
            AccountBook accountBook, IdIndex identities, String instrumentId) {
        Integer symbolId = identities.findSymbolId(instrumentId);
        if (symbolId == null) return new CoreFundingProgressView(0, true, 0, 0);
        SystemFunds systemFunds = accountBook.systemFunds();
        SystemFunds.FundingProgressRuntime progress = systemFunds.fundingProgress(symbolId);
        return progress == null
                ? new CoreFundingProgressView(systemFunds.fundingSettlement(symbolId), true, 0, 0)
                : new CoreFundingProgressView(
                        progress.settlementId(), false, progress.nextCursorUserId(), 0);
    }

    public static CoreSettlementProgressView settlementProgress(
            AccountBook accountBook, IdIndex identities, String instrumentId) {
        Integer symbolId = identities.findSymbolId(instrumentId);
        if (symbolId == null) return new CoreSettlementProgressView(0, true, true, 0, 0, 0, 0);
        SystemFunds systemFunds = accountBook.systemFunds();
        SystemFunds.LifecycleProgressRuntime progress = systemFunds.lifecycleProgress(symbolId);
        return progress == null
                ? new CoreSettlementProgressView(
                        systemFunds.lifecycleSettlement(symbolId), true, true, 0, 0, 0, 0)
                : new CoreSettlementProgressView(
                        progress.settlementId(),
                        false,
                        progress.ordersComplete(),
                        progress.nextCursorOrderId(),
                        progress.nextCursorUserId(),
                        0,
                        0,
                        progress.requiredInsuranceUnits());
    }

    public static CoreAlgoOrderView algoOrder(AccountBook accountBook, long algoOrderId) {
        CoreAlgoOrderState state = accountBook.algoOrder(algoOrderId);
        if (state == null) return null;
        if (state.childOrderIds().size() > MAX_INDEX_SCAN) throw new QueryTooLargeException();
        long executed = state.retiredExecutedQuantitySteps();
        long active = 0;
        int activeCount = 0;
        for (long childOrderId : state.childOrderIds()) {
            Order child = accountBook.order(childOrderId);
            if (child == null) continue;
            executed = Math.addExact(executed, child.executedQuantitySteps());
            if (child.status() == CoreOrderStatus.OPEN) {
                active = Math.addExact(active, child.remainingQuantitySteps());
                activeCount++;
            }
        }
        return new CoreAlgoOrderView(
                state.algoOrderId(),
                state.userId(),
                state.clientAlgoOrderId(),
                state.instrumentId(),
                state.algoTypeCode(),
                state.side(),
                state.priceTicks(),
                state.quantitySteps(),
                state.childQuantitySteps(),
                state.intervalSeconds(),
                state.durationSeconds(),
                state.marginMode(),
                state.positionSide(),
                state.reduceOnly(),
                state.timeInForce(),
                state.statusCode(),
                state.currentOrderId(),
                state.rejectReason(),
                state.startAtEpochMillis(),
                state.nextSliceAtEpochMillis(),
                state.createdAtEpochMillis(),
                state.updatedAtEpochMillis(),
                state.revision(),
                state.childOrderIds(),
                executed,
                active,
                activeCount,
                state.pendingClosedChildId());
    }

    public static List<CoreCancelAllAfterView> cancelAllAfter(
            AccountBook accountBook, Iterable<CoreCancelAllAfterKey> keys) {
        ArrayList<CoreCancelAllAfterView> result = new ArrayList<>();
        int scanned = 0;
        for (CoreCancelAllAfterKey key : keys) {
            if (key == null) continue;
            if (++scanned > MAX_INDEX_SCAN) throw new QueryTooLargeException();
            CoreCancelAllAfterState state = accountBook.cancelAllAfterTimer(key);
            if (state != null) result.add(state.view());
            if (result.size() == MAX_QUERY_ENTITIES) break;
        }
        return List.copyOf(result);
    }
}
