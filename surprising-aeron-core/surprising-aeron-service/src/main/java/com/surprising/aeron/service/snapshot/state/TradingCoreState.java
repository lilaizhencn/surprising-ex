package com.surprising.aeron.service.snapshot.state;

import com.surprising.aeron.model.*;
import com.surprising.aeron.model.CoreStateModels.*;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.service.account.UserAccountSnapshot;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.order.OrderFundsReservation.Snapshot;
import com.surprising.aeron.service.treasury.CoreTreasuryState;
import com.surprising.aeron.support.collection.StateMapSupport;
import com.surprising.product.api.ProductLine;
import java.util.Map;
import java.util.TreeMap;

/** 单个产品线的冷状态视图，用于恢复、导出和明确边界上的业务核对。 */
public record TradingCoreState(
        ProductLine productLine,
        long revision,
        Map<Long, UserAccountSnapshot> users,
        Map<Long, CoreOrderState> orders,
        Map<String, CoreInstrument> instruments,
        CoreRiskState riskState,
        CoreTreasuryState treasuryState,
        Map<CoreLeverageKey, Long> leverages,
        Map<Long, CoreAlgoOrderState> algoOrders,
        Map<CoreCancelAllAfterKey, CoreCancelAllAfterState> cancelAllAfterTimers,
        Map<ClientOrderKey, Long> clientOrderIndex,
        Map<Long, CoreTriggerOrderState> triggerOrders) {
    public TradingCoreState {
        if (productLine == null
                || revision < 0
                || users == null
                || orders == null
                || instruments == null
                || riskState == null
                || treasuryState == null
                || leverages == null
                || algoOrders == null
                || cancelAllAfterTimers == null
                || triggerOrders == null) {
            throw new IllegalArgumentException("invalid trading core state");
        }
        Map<Long, UserAccountSnapshot> sortedUsers = StateMapSupport.freezeSorted(users);
        Map<Long, CoreOrderState> sortedOrders = StateMapSupport.freezeSorted(orders);
        sortedUsers.forEach((userId, user) -> validateUser(productLine, userId, user));
        sortedOrders.forEach(
                (orderId, order) -> validateOrder(productLine, sortedUsers, orderId, order));
        CoreGuards.rejectIf(
                clientOrderIndex == null,
                "client order index is required for an authoritative state transition");
        Map<ClientOrderKey, Long> sortedClientOrders =
                StateMapSupport.freezeSorted(clientOrderIndex);
        int clientOrderCount = 0;
        for (CoreOrderState order : sortedOrders.values()) {
            if (order.clientOrderId().isEmpty()) continue;
            Long indexed =
                    sortedClientOrders.get(
                            new ClientOrderKey(order.userId(), order.clientOrderId()));
            CoreGuards.rejectIf(
                    indexed == null || indexed.longValue() != order.orderId(),
                    "client order index does not match authoritative orders");
            clientOrderCount++;
        }
        CoreGuards.rejectIf(
                clientOrderCount != sortedClientOrders.size(),
                "client order index does not match authoritative orders");
        users = sortedUsers;
        orders = sortedOrders;
        instruments = StateMapSupport.freezeSorted(instruments);
        leverages = StateMapSupport.freezeSorted(leverages);
        algoOrders = StateMapSupport.freezeSorted(algoOrders);
        Map<CoreCancelAllAfterKey, CoreCancelAllAfterState> sortedTimers =
                StateMapSupport.freezeSorted(cancelAllAfterTimers);
        sortedTimers.forEach(TradingCoreState::validateTimer);
        cancelAllAfterTimers = sortedTimers;
        clientOrderIndex = sortedClientOrders;
        Map<Long, CoreTriggerOrderState> sortedTriggers =
                StateMapSupport.freezeSorted(triggerOrders);
        sortedTriggers.forEach(
                (id, trigger) -> validateTrigger(productLine, sortedUsers, id, trigger));
        triggerOrders = sortedTriggers;
    }

    public TradingCoreState(
            ProductLine productLine,
            long revision,
            Map<Long, UserAccountSnapshot> users,
            Map<Long, CoreOrderState> orders,
            Map<String, CoreInstrument> instruments,
            CoreRiskState riskState,
            CoreTreasuryState treasuryState,
            Map<CoreLeverageKey, Long> leverages,
            Map<Long, CoreAlgoOrderState> algoOrders,
            Map<CoreCancelAllAfterKey, CoreCancelAllAfterState> cancelAllAfterTimers,
            Map<Long, CoreTriggerOrderState> triggerOrders) {
        this(
                productLine,
                revision,
                users,
                orders,
                instruments,
                riskState,
                treasuryState,
                leverages,
                algoOrders,
                cancelAllAfterTimers,
                deriveClientOrderIndex(orders),
                triggerOrders);
    }

    public static TradingCoreState empty(ProductLine productLine) {
        return new TradingCoreState(
                productLine,
                0,
                Map.of(),
                Map.of(),
                Map.of(),
                CoreRiskState.empty(),
                CoreTreasuryState.empty(),
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of());
    }

    private static void validateUser(
            ProductLine productLine, long userId, UserAccountSnapshot user) {
        CoreGuards.rejectIf(
                userId != user.userId() || user.productLine() != productLine,
                "user state belongs to another partition");
    }

    private static void validateOrder(
            ProductLine productLine,
            Map<Long, UserAccountSnapshot> users,
            long orderId,
            CoreOrderState order) {
        CoreGuards.rejectIf(
                orderId != order.orderId()
                        || order.productLine() != productLine
                        || !users.containsKey(order.userId()),
                "order state belongs to another partition");
    }

    private static void validateTimer(CoreCancelAllAfterKey key, CoreCancelAllAfterState timer) {
        CoreGuards.rejectIf(
                !key.equals(timer.key()),
                "cancel-all-after key does not match authoritative timer");
    }

    private static void validateTrigger(
            ProductLine productLine,
            Map<Long, UserAccountSnapshot> users,
            Object id,
            CoreTriggerOrderState trigger) {
        CoreGuards.rejectIf(
                !id.equals(trigger.triggerOrderId())
                        || trigger.productLine() != productLine
                        || !users.containsKey(trigger.userId()),
                "trigger order state belongs to another partition");
    }

    public long businessStateHash() {
        long hash =
                CoreStateHash.mix(
                        CoreStateHash.start(),
                        com.surprising.aeron.service.snapshot.state.SnapshotEnumCodes.encode(
                                productLine));
        hash = CoreStateHash.mix(hash, revision);
        for (UserAccountSnapshot user : users.values()) hash = hashUser(hash, user);
        for (CoreOrderState order : orders.values()) {
            if (order.status().terminal()) continue;
            hash = hashOrder(hash, order);
        }
        for (Map.Entry<CoreLeverageKey, Long> entry : leverages.entrySet()) {
            hash = CoreStateHash.mix(hash, entry.getKey().userId());
            hash = CoreStateHash.mix(hash, entry.getKey().instrumentId());
            hash = CoreStateHash.mix(hash, entry.getKey().marginMode().wireCode());
            hash = CoreStateHash.mix(hash, entry.getValue());
        }
        for (CoreAlgoOrderState algo : algoOrders.values()) {
            if (algo.terminal()) continue;
            hash = CoreStateHash.mix(hash, algo.algoOrderId());
            hash = CoreStateHash.mix(hash, algo.userId());
            hash = CoreStateHash.mix(hash, algo.instrumentId());
            hash = CoreStateHash.mix(hash, algo.statusCode());
            hash = CoreStateHash.mix(hash, algo.updatedAtEpochMillis());
            hash = CoreStateHash.mix(hash, algo.revision());
            if (algo.retiredExecutedQuantitySteps() != 0 || algo.pendingClosedChildId() != 0) {
                hash = CoreStateHash.mix(hash, "algo-retired-progress");
                hash = CoreStateHash.mix(hash, algo.retiredExecutedQuantitySteps());
                hash = CoreStateHash.mix(hash, algo.pendingClosedChildId());
            }
            for (long childOrderId : algo.childOrderIds())
                hash = CoreStateHash.mix(hash, childOrderId);
        }
        for (CoreCancelAllAfterState timer : cancelAllAfterTimers.values()) {
            hash = CoreStateHash.mix(hash, timer.userId());
            hash = CoreStateHash.mix(hash, timer.symbolScope());
            hash = CoreStateHash.mix(hash, timer.status().wireCode());
            hash = CoreStateHash.mix(hash, timer.triggerAtEpochMillis());
            hash = CoreStateHash.mix(hash, timer.updatedAtEpochMillis());
            hash = CoreStateHash.mix(hash, timer.revision());
        }
        for (CoreTriggerOrderState t : triggerOrders.values()) {
            if (!t.status().open()) continue;
            hash =
                    CoreStateHash.mixAll(
                            CoreStateHash.mix(
                                    CoreStateHash.mixAll(hash, t.triggerOrderId(), t.userId()),
                                    t.instrumentId()),
                            t.side().wireCode(),
                            SnapshotEnumCodes.encode(t.triggerType()),
                            SnapshotEnumCodes.encode(t.triggerCondition()),
                            t.triggerPriceTicks(),
                            t.highestPriceTicks(),
                            t.lowestPriceTicks(),
                            SnapshotEnumCodes.encode(t.status()),
                            t.placedOrderId(),
                            t.triggerSequence(),
                            t.triggeredPriceTicks(),
                            t.updatedAtEpochMillis(),
                            t.revision());
            if (t.priceSource()
                    != com.surprising.aeron.protocol.CoreProtocolModels.CoreTriggerPriceSource
                            .MARK) {
                hash = CoreStateHash.mix(hash, SnapshotEnumCodes.encode(t.priceSource()));
            }
        }
        for (CoreMarkPriceState m : riskState.markPrices().values()) {
            hash =
                    CoreStateHash.mixAll(
                            CoreStateHash.mix(hash, m.instrumentId()),
                            m.markPriceTicks(),
                            m.indexPriceTicks());
            if (productLine.isOptionProduct())
                hash = CoreStateHash.mix(hash, m.forwardPriceTicks());
            hash = CoreStateHash.mixAll(hash, m.priceSequence(), m.generatedAtEpochMillis());
            if (m.lastPriceTicks() > 0) hash = CoreStateHash.mix(hash, m.lastPriceTicks());
        }
        for (CoreRiskSnapshot r : riskState.snapshots().values()) {
            hash =
                    CoreStateHash.mixAll(
                            CoreStateHash.mix(
                                    CoreStateHash.mix(hash, r.userId()), r.instrumentId()),
                            r.positionSide().wireCode(),
                            r.priceSequence(),
                            r.equityUnits(),
                            r.unrealizedPnlUnits(),
                            r.maintenanceMarginUnits(),
                            r.marginRatioPpm(),
                            SnapshotEnumCodes.encode(r.status()));
        }
        for (CoreLiquidationState l : riskState.liquidations().values()) {
            if (l.terminal()) continue;
            hash =
                    CoreStateHash.mixAll(
                            CoreStateHash.mix(
                                    CoreStateHash.mixAll(hash, l.liquidationId(), l.userId()),
                                    l.instrumentId()),
                            l.marginMode().wireCode(),
                            l.positionSide().wireCode(),
                            l.triggerPriceSequence(),
                            l.signedQuantitySteps(),
                            l.closeQuantitySteps(),
                            l.deficitUnits(),
                            l.executionPriceTicks(),
                            l.liquidationFeeRatePpm(),
                            l.liquidationFeeUnits(),
                            SnapshotEnumCodes.encode(l.status()),
                            l.nextCancelOrderId());
        }
        for (CoreRiskState.RiskScan s : riskState.scans().values()) {
            hash =
                    CoreStateHash.mixAll(
                            CoreStateHash.mix(hash, s.instrumentId()),
                            s.accountLaneId(),
                            s.priceSequence(),
                            s.scanStartPriceSequence(),
                            s.riskComplete() ? 1 : 0,
                            s.triggerComplete() ? 1 : 0,
                            s.triggerPhase(),
                            s.triggerPriceCursor(),
                            s.triggerOrderCursor(),
                            s.triggerUpperId(),
                            s.triggerMarkPriceTicks(),
                            s.triggerGeneratedAtEpochMillis(),
                            s.triggerOcoOrderId(),
                            s.triggerOcoCursor(),
                            s.lastScheduledRevision(),
                            s.laneProgress().size());
            for (RiskLaneProgress p : s.laneProgress()) {
                hash =
                        CoreStateHash.mixAll(
                                CoreStateHash.mix(
                                        CoreStateHash.mixAll(
                                                hash,
                                                p.lastUserId(),
                                                p.complete() ? 1 : 0,
                                                p.userId(),
                                                p.phase()),
                                        p.positionCursor()),
                                p.reservationCursor(),
                                p.unrealizedPnlUnits(),
                                p.maintenanceMarginUnits(),
                                p.isolatedMarginUnits(),
                                p.isolatedReservationUnits(),
                                p.userRevision(),
                                p.marketRevision());
            }
        }
        var sc = riskState.scanControl();
        hash =
                CoreStateHash.mixAll(
                        CoreStateHash.mix(
                                CoreStateHash.mixAll(
                                        hash,
                                        riskState.nextLiquidationId(),
                                        riskState.marketRevision(),
                                        sc.version()),
                                sc.ruleName()),
                        sc.enabled() ? 1 : 0,
                        sc.scanDelayMs(),
                        sc.scanBatchSize());
        hash =
                CoreStateHash.mix(
                        CoreStateHash.mix(CoreStateHash.mix(hash, sc.updatedBy()), sc.reason()),
                        sc.updatedAtEpochMillis());
        hash = CoreStateHash.mixMap(hash, "treasuryFee", treasuryState.feeBalances());
        hash = CoreStateHash.mixMap(hash, "treasuryInsurance", treasuryState.insuranceBalances());
        hash = CoreStateHash.mixMap(hash, "treasuryDeficit", treasuryState.insuranceDeficits());
        hash =
                CoreStateHash.mixMap(
                        hash, "treasuryLiquidationFee", treasuryState.liquidationFeeBalances());
        hash =
                CoreStateHash.mixMap(
                        hash, "treasuryFundingResidual", treasuryState.fundingResidualBalances());
        hash =
                CoreStateHash.mixMap(
                        hash, "treasuryRoundingResidual", treasuryState.roundingResidualBalances());
        hash =
                CoreStateHash.mixMap(
                        hash, "treasuryClearingPnl", treasuryState.clearingPnlBalances());
        hash =
                CoreStateHash.mixMap(
                        hash, "treasuryFundingSettlement", treasuryState.fundingSettlements());
        hash = CoreStateHash.mix(hash, "treasuryFundingProgress");
        for (var e : treasuryState.fundingProgress().entrySet()) {
            var p = e.getValue();
            hash =
                    CoreStateHash.mixAll(
                            CoreStateHash.mix(hash, e.getKey()),
                            p.settlementId(),
                            p.fundingRatePpm(),
                            p.markPriceTicks(),
                            p.nextCursorUserId());
        }
        hash =
                CoreStateHash.mixMap(
                        hash, "treasuryLifecycleSettlement", treasuryState.lifecycleSettlements());
        hash = CoreStateHash.mix(hash, "treasuryLifecycleProgress");
        for (var e : treasuryState.lifecycleProgress().entrySet()) {
            var p = e.getValue();
            hash =
                    CoreStateHash.mixAll(
                            CoreStateHash.mix(
                                    CoreStateHash.mix(hash, p.requiredInsuranceUnits()),
                                    e.getKey()),
                            p.settlementId(),
                            p.settlementPriceTicks(),
                            p.ordersComplete() ? 1 : 0,
                            p.nextCursorOrderId(),
                            p.nextCursorUserId());
        }
        return hash;
    }

    static long hashUser(long initial, UserAccountSnapshot user) {
        long hash =
                CoreStateHash.mixAll(
                        initial,
                        SnapshotEnumCodes.encode(user.productLine()),
                        user.userId(),
                        user.revision(),
                        user.positionMode().wireCode());
        for (AssetBalance b : user.balances().values()) {
            hash =
                    CoreStateHash.mixAll(
                            CoreStateHash.mix(hash, b.asset()),
                            b.availableUnits(),
                            b.lockedUnits());
        }
        for (Snapshot r : user.reservations().values()) {
            if (r.remainingUnits() == 0) continue;
            hash =
                    CoreStateHash.mixAll(
                            CoreStateHash.mix(
                                    CoreStateHash.mix(
                                            CoreStateHash.mix(
                                                    CoreStateHash.mix(hash, r.orderId()),
                                                    r.instrumentId()),
                                            r.kind().wireCode()),
                                    r.asset()),
                            r.reservedUnits(),
                            r.releasedUnits(),
                            r.consumedUnits(),
                            r.orderQuantitySteps());
        }
        for (CorePositionState p : user.positions().values()) {
            hash =
                    CoreStateHash.mixAll(
                            CoreStateHash.mix(
                                    CoreStateHash.mix(hash, p.instrumentId()), p.marginAsset()),
                            p.marginMode().wireCode(),
                            p.positionSide().wireCode(),
                            p.signedQuantitySteps(),
                            p.entryPriceTicks(),
                            p.entryValueTicks(),
                            p.realizedPnlUnits(),
                            p.positionMarginUnits());
        }
        return hash;
    }

    static long hashOrder(long initial, CoreOrderState o) {
        long h =
                CoreStateHash.mixAll(
                        CoreStateHash.mix(
                                CoreStateHash.mixAll(
                                        initial,
                                        o.orderId(),
                                        SnapshotEnumCodes.encode(o.productLine()),
                                        o.userId()),
                                o.instrumentId()),
                        o.side().wireCode(),
                        o.priceTicks(),
                        o.matchingPriceTicks(),
                        o.quantitySteps(),
                        o.executedQuantitySteps(),
                        o.remainingQuantitySteps(),
                        o.reduceOnly() ? 1 : 0,
                        o.marginMode().wireCode(),
                        o.positionSide().wireCode(),
                        o.orderType().wireCode(),
                        o.timeInForce().wireCode(),
                        o.postOnly() ? 1 : 0);
        return CoreStateHash.mixAll(
                CoreStateHash.mix(h, o.clientOrderId()),
                o.commandId().getMostSignificantBits(),
                o.commandId().getLeastSignificantBits(),
                o.makerFeeRatePpm(),
                o.takerFeeRatePpm(),
                o.cumulativeFeeUnits(),
                o.executedValueHigh(),
                o.executedValueLow(),
                o.createdAtEpochMillis(),
                o.updatedAtEpochMillis(),
                o.clusterPosition(),
                SnapshotEnumCodes.encode(o.status()),
                o.revision());
    }

    private static Map<ClientOrderKey, Long> deriveClientOrderIndex(
            Map<Long, CoreOrderState> orders) {
        Map<ClientOrderKey, Long> index = new TreeMap<>();
        if (orders != null) {
            for (CoreOrderState order : orders.values()) {
                if (!order.clientOrderId().isEmpty()) {
                    ClientOrderKey key = new ClientOrderKey(order.userId(), order.clientOrderId());
                    CoreGuards.rejectIf(
                            index.put(key, order.orderId()) != null,
                            "duplicate clientOrderId for user");
                }
            }
        }
        return index;
    }

    /** 客户端单号的用户范围排序键，避免不同用户相同单号互相覆盖。 */
    public record ClientOrderKey(long userId, String clientOrderId)
            implements Comparable<ClientOrderKey> {
        public ClientOrderKey {
            CoreGuards.rejectIf(
                    userId <= 0 || CoreGuards.isBlank(clientOrderId), "invalid client order key");
        }

        @Override
        public int compareTo(ClientOrderKey other) {
            int userComparison = Long.compare(userId, other.userId);
            return userComparison != 0
                    ? userComparison
                    : clientOrderId.compareTo(other.clientOrderId);
        }
    }
}
