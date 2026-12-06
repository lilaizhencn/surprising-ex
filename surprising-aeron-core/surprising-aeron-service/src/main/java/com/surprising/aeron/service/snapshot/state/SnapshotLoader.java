package com.surprising.aeron.service.snapshot.state;

import com.surprising.aeron.config.*;
import com.surprising.aeron.model.*;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.service.account.*;
import com.surprising.aeron.service.core.AccountBook;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.core.index.*;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.market.MarkPrice;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.service.risk.*;
import com.surprising.aeron.service.snapshot.state.TradingCoreState.ClientOrderKey;
import com.surprising.aeron.service.treasury.SystemFunds;
import java.util.Map;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/**
 * 把已解码的交易状态装回可变运行时的恢复入口。完成后清除本次装载变化并释放线程归属，交给后续运行线程接管。这里只恢复内存，不负责读取快照字节或启动
 * Cluster。构造约定：工具类仅提供恢复转换，不创建实例。
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class SnapshotLoader {
    public static AccountBook loadSnapshot(TradingCoreState source, IdIndex identities) {
        return loadSnapshot(source, identities, CoreConfiguration.standaloneLaneTopology());
    }

    public static AccountBook loadSnapshot(
            TradingCoreState source, IdIndex identities, LaneTopology topology) {
        return loadSnapshot(source, identities, topology, CoreRuntimeConfiguration.standalone());
    }

    public static AccountBook loadSnapshot(
            TradingCoreState source,
            IdIndex identities,
            LaneTopology topology,
            CoreRuntimeConfiguration configuration) {
        CoreGuards.rejectIf(
                source == null || identities == null, "source and identities are required");
        AccountBook accountBook = new AccountBook(topology, configuration);
        identities.bindClientLanes(accountBook);
        accountBook.replaceAuxiliaryState(source);
        source.instruments()
                .values()
                .forEach(instrument -> {
                    identities.symbolId(instrument.instrumentIdValue());
                    identities.assetId(instrument.baseAsset());
                    identities.assetId(instrument.quoteAsset());
                    identities.assetId(instrument.settleAsset());
                });
        source.users()
                .forEach((userId, user) -> {
                    accountBook.putUser(
                            new UserAccount(
                                    user.productLine(),
                                    userId,
                                    user.revision(),
                                    user.positionMode()));
                    user.balances()
                            .forEach((asset, balance) ->
                                    accountBook.putBalance(
                                            new AccountBalance(
                                                    userId,
                                                    identities.assetId(asset),
                                                    balance.availableUnits(),
                                                    balance.lockedUnits())));
                    user.reservations()
                            .forEach((orderId, reservation) ->
                                    accountBook.putReservation(
                                            toRuntimeReservation(userId, reservation, identities)));
                    user.positions()
                            .forEach((positionKey, position) ->
                                    accountBook.putPosition(
                                            identities.positionKey(userId, positionKey),
                                            new Position(
                                                    userId,
                                                    identities.symbolId(position.instrumentId()),
                                                    identities.assetId(position.marginAsset()),
                                                    position.marginMode(),
                                                    position.positionSide(),
                                                    requireInstrument(
                                                            source, position.instrumentId()),
                                                    position.signedQuantitySteps(),
                                                    position.entryPriceTicks(),
                                                    position.entryValueTicks(),
                                                    position.realizedPnlUnits(),
                                                    position.positionMarginUnits())));
                });
        source.treasuryState()
                .feeBalances()
                .forEach((asset, units) ->
                        accountBook.systemFunds().setFee(identities.assetId(asset), units));
        source.treasuryState()
                .insuranceBalances()
                .forEach((asset, units) ->
                        accountBook
                                .systemFunds()
                                .setInsurance(
                                        identities.assetId(asset),
                                        units,
                                        source.treasuryState()
                                                .insuranceDeficits()
                                                .getOrDefault(asset, 0L)));
        source.treasuryState()
                .insuranceDeficits()
                .forEach((asset, units) -> {
                    if (!source.treasuryState().insuranceBalances().containsKey(asset)) {
                        accountBook.systemFunds().setInsurance(identities.assetId(asset), 0, units);
                    }
                });
        source.treasuryState()
                .liquidationFeeBalances()
                .forEach((asset, units) ->
                        accountBook
                                .systemFunds()
                                .setLiquidationFee(identities.assetId(asset), units));
        source.treasuryState()
                .fundingResidualBalances()
                .forEach((asset, units) ->
                        accountBook
                                .systemFunds()
                                .setFundingResidual(identities.assetId(asset), units));
        source.treasuryState()
                .roundingResidualBalances()
                .forEach((asset, units) ->
                        accountBook
                                .systemFunds()
                                .setRoundingResidual(identities.assetId(asset), units));
        source.treasuryState()
                .clearingPnlBalances()
                .forEach((asset, units) ->
                        accountBook.systemFunds().setClearingPnl(identities.assetId(asset), units));
        source.treasuryState()
                .fundingSettlements()
                .forEach((instrumentId, settlementId) ->
                        accountBook
                                .systemFunds()
                                .setFundingSettlement(
                                        identities.symbolId(instrumentId), settlementId));
        source.treasuryState()
                .fundingProgress()
                .forEach((instrumentId, progress) ->
                        accountBook
                                .systemFunds()
                                .setFundingProgress(
                                        identities.symbolId(instrumentId),
                                        new SystemFunds.FundingProgressRuntime(
                                                progress.settlementId(),
                                                requireInstrument(source, instrumentId),
                                                progress.fundingRatePpm(),
                                                progress.nextCursorUserId(),
                                                progress.markPriceTicks())));
        source.treasuryState()
                .lifecycleSettlements()
                .forEach((instrumentId, settlementId) ->
                        accountBook
                                .systemFunds()
                                .setLifecycleSettlement(
                                        identities.symbolId(instrumentId), settlementId));
        source.treasuryState()
                .lifecycleProgress()
                .forEach((instrumentId, progress) -> {
                    requireInstrument(source, instrumentId);
                    accountBook
                            .systemFunds()
                            .setLifecycleProgress(
                                    identities.symbolId(instrumentId),
                                    new SystemFunds.LifecycleProgressRuntime(
                                            progress.settlementId(),
                                            progress.settlementPriceTicks(),
                                            progress.ordersComplete(),
                                            progress.nextCursorOrderId(),
                                            progress.nextCursorUserId(),
                                            progress.requiredInsuranceUnits()));
                });
        source.riskState()
                .liquidations()
                .forEach((liquidationId, liquidation) ->
                        accountBook.putLiquidation(
                                new RiskScanner.LiquidationOrder(
                                        liquidationId,
                                        liquidation.userId(),
                                        identities.symbolId(liquidation.instrumentId()),
                                        liquidation.marginMode(),
                                        liquidation.positionSide(),
                                        requireInstrument(source, liquidation.instrumentId()),
                                        liquidation.triggerPriceSequence(),
                                        liquidation.signedQuantitySteps(),
                                        liquidation.closeQuantitySteps(),
                                        liquidation.deficitUnits(),
                                        liquidation.executionPriceTicks(),
                                        liquidation.liquidationFeeRatePpm(),
                                        liquidation.liquidationFeeUnits(),
                                        liquidation.status(),
                                        liquidation.nextCancelOrderId())));
        source.riskState()
                .markPrices()
                .forEach((instrumentId, mark) ->
                        accountBook.putMarkPrice(
                                new MarkPrice(
                                        identities.symbolId(instrumentId),
                                        requireInstrument(source, instrumentId),
                                        mark.markPriceTicks(),
                                        mark.indexPriceTicks(),
                                        mark.forwardPriceTicks(),
                                        mark.priceSequence(),
                                        mark.generatedAtEpochMillis(),
                                        mark.lastPriceTicks())));
        source.riskState()
                .snapshots()
                .forEach((key, risk) ->
                        accountBook.putRiskSnapshot(
                                identities.positionKey(
                                        risk.userId(),
                                        positionKey(risk.instrumentId(), risk.positionSide())),
                                new RiskMarginCalculator.Snapshot(
                                        risk.userId(),
                                        identities.symbolId(risk.instrumentId()),
                                        risk.positionSide(),
                                        risk.priceSequence(),
                                        risk.equityUnits(),
                                        risk.unrealizedPnlUnits(),
                                        risk.maintenanceMarginUnits(),
                                        risk.marginRatioPpm())));
        source.riskState()
                .scans()
                .forEach((instrumentId, scan) ->
                        accountBook.putRiskScan(
                                new RiskScanner.State(
                                        identities.symbolId(instrumentId),
                                        scan.accountLaneId(),
                                        scan.priceSequence(),
                                        scan.scanStartPriceSequence(),
                                        scan.riskComplete(),
                                        scan.triggerComplete(),
                                        scan.triggerPhase(),
                                        scan.triggerPriceCursor(),
                                        scan.triggerOrderCursor(),
                                        scan.triggerUpperId(),
                                        scan.triggerMarkPriceTicks(),
                                        scan.triggerGeneratedAtEpochMillis(),
                                        scan.triggerOcoOrderId(),
                                        scan.triggerOcoCursor(),
                                        scan.lastScheduledRevision(),
                                        scan.laneProgress())));
        accountBook.setNextLiquidationId(source.riskState().nextLiquidationId());
        accountBook.setMarketRevision(source.riskState().marketRevision());
        source.orders()
                .forEach((orderId, order) -> {
                    accountBook.putOrder(
                            toRuntimeOrder(
                                    order,
                                    identities,
                                    requireInstrument(source, order.instrumentId())));
                    if (!order.clientOrderId().isEmpty())
                        accountBook.putClientOrder(
                                order.userId(),
                                identities.clientKey(order.userId(), order.clientOrderId()),
                                orderId);
                });
        validateClientIndex(source, accountBook, identities);
        PositionUserIndex positionUserIndex = new PositionUserIndex(source, topology);
        OpenInterestIndex openInterestIndex = new OpenInterestIndex(source);
        TriggerOrderIndex triggerOrderIndex = new TriggerOrderIndex(source);
        AlgoOrderIndex algoOrderIndex = new AlgoOrderIndex(source);
        LiquidationIndex liquidationIndex = new LiquidationIndex(source);
        CancelAllAfterIndex cancelAllAfterIndex = new CancelAllAfterIndex(source);
        ActiveOrderIndex activeOrderIndex = new ActiveOrderIndex(source);
        AdlPositionIndex adlPositionIndex = new AdlPositionIndex(source, identities);
        BizIndex bizIndex =
                new BizIndex(
                        positionUserIndex,
                        openInterestIndex,
                        triggerOrderIndex,
                        algoOrderIndex,
                        liquidationIndex,
                        cancelAllAfterIndex,
                        activeOrderIndex,
                        adlPositionIndex);
        accountBook.bindFactIndexes(bizIndex, identities);
        accountBook.rebuildAccountLaneHashes();
        accountBook.clearChangedKeys();
        accountBook.releaseOwnerForHandoff();
        identities.releaseOwnerForHandoff();
        return accountBook;
    }

    private static void validateClientIndex(
            TradingCoreState source, AccountBook accountBook, IdIndex identities) {
        for (Map.Entry<ClientOrderKey, Long> entry : source.clientOrderIndex().entrySet()) {
            ClientOrderKey key = entry.getKey();
            long clientKey = identities.clientKey(key.userId(), key.clientOrderId());
            Long projectedOrderId = accountBook.orderIdByClient(key.userId(), clientKey);
            if (!Long.valueOf(entry.getValue()).equals(projectedOrderId))
                throw new IllegalStateException("runtime client order projection mismatch: " + key);
        }
    }

    public static Order toRuntimeOrder(
            CoreOrderState order, IdIndex identities, CoreInstrument instrument) {
        return new Order(
                order.orderId(),
                order.productLine(),
                order.userId(),
                identities.symbolId(order.instrumentId()),
                instrument,
                order.side(),
                order.matchingPriceTicks(),
                order.quantitySteps(),
                order.executedQuantitySteps(),
                order.remainingQuantitySteps(),
                order.reduceOnly(),
                order.marginMode(),
                order.positionSide(),
                order.orderType(),
                order.timeInForce(),
                order.postOnly(),
                order.clientOrderId(),
                order.commandId(),
                order.makerFeeRatePpm(),
                order.takerFeeRatePpm(),
                order.cumulativeFeeUnits(),
                order.executedValueHigh(),
                order.executedValueLow(),
                order.createdAtEpochMillis(),
                order.updatedAtEpochMillis(),
                order.clusterPosition(),
                order.status(),
                order.revision());
    }

    static OrderFundsReservation toRuntimeReservation(
            long userId, OrderFundsReservation.Snapshot reservation, IdIndex identities) {
        return new OrderFundsReservation(
                reservation.orderId(),
                userId,
                identities.symbolId(reservation.instrumentId()),
                reservation.kind(),
                identities.assetId(reservation.asset()),
                reservation.reservedUnits(),
                reservation.releasedUnits(),
                reservation.consumedUnits(),
                reservation.orderQuantitySteps());
    }

    private static String positionKey(
            String instrumentId,
            com.surprising.aeron.protocol.CoreProtocolModels.CorePositionSide side) {
        String normalized = InstrumentId.requireValid(instrumentId);
        return side.hedgeSide() ? normalized + ':' + side.name() : normalized;
    }

    private static CoreInstrument requireInstrument(TradingCoreState source, String instrumentId) {
        CoreInstrument instrument =
                source.instruments().get(InstrumentId.requireValid(instrumentId));
        if (instrument == null)
            throw new IllegalStateException("instrument is not registered: " + instrumentId);
        return instrument;
    }
}
