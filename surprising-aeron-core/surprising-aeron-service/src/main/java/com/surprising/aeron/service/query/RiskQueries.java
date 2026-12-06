package com.surprising.aeron.service.query;

import com.surprising.aeron.model.CoreStateModels.CoreRiskStatus;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.account.AccountBalance;
import com.surprising.aeron.service.core.*;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.market.MarkPrice;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.support.math.*;
import java.util.*;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/** 按查询时的持仓和行情即时计算风险及 ADL 候选，不把后台分批强平扫描的旧风险缓存直接当查询结果。生产查询由 Owner 固定市场输入，再由所属账户 Lane 读取账户。 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class RiskQueries {
    private static final Comparator<CoreAdlCandidateView> ADL_ORDER =
            Comparator.comparingLong(CoreAdlCandidateView::priorityScorePpm)
                    .reversed()
                    .thenComparing(
                            Comparator.comparingLong(CoreAdlCandidateView::unrealizedProfitUnits)
                                    .reversed())
                    .thenComparingLong(CoreAdlCandidateView::userId)
                    .thenComparing(CoreAdlCandidateView::instrumentId);
    private static final long PPM = 1_000_000L;

    public static List<CoreRiskSnapshotView> userSnapshots(
            AccountBook accountBook, IdIndex identities, long userId, MarketInputs markets) {
        CoreGuards.rejectIf(userId <= 0 || markets == null, "risk query Lane inputs are required");
        ArrayList<CoreRiskSnapshotView> result = new ArrayList<>();
        if (accountBook.positionCountForUser(userId) > OperationalQueries.MAX_INDEX_SCAN)
            throw new QueryTooLargeException();
        var values = new ArrayList<PositionValuation>();
        var cross = new java.util.HashMap<String, long[]>();
        var wallets = new java.util.HashMap<String, Long>();
        for (long key : accountBook.positionKeysForUser(userId)) {
            Position position = accountBook.position(key);
            if (position == null || position.signedQuantitySteps() == 0) continue;
            if (values.size() >= OperationalQueries.MAX_QUERY_ENTITIES)
                throw new QueryTooLargeException();
            CoreInstrument instrument = markets.instrument(position.symbolId());
            MarkPrice mark = markets.mark(position.symbolId());
            CoreGuards.rejectStateIf(
                    instrument == null || mark == null, "risk query source is missing");
            long quantity = position.signedQuantitySteps();
            long pnl =
                    CoreContractMath.pnlUnits(
                            instrument,
                            quantity,
                            position.entryPriceTicks(),
                            mark.markPriceTicks());
            long maintenance =
                    CoreContractMath.maintenanceMarginUnits(
                            instrument,
                            quantity,
                            mark.markPriceTicks(),
                            mark.indexPriceTicks(),
                            mark.forwardPriceTicks());
            long equityDelta =
                    instrument.contractType().isOption()
                            ? OptionContractMath.optionMarketValueUnits(
                                    instrument, quantity, mark.markPriceTicks())
                            : pnl;
            long notional =
                    CoreContractMath.notionalUnits(
                            instrument, Math.absExact(quantity), mark.markPriceTicks());
            values.add(
                    new PositionValuation(
                            position, instrument, mark, pnl, maintenance, equityDelta, notional));
            wallets.computeIfAbsent(
                    instrument.settleAsset(),
                    asset -> crossWalletBalance(accountBook, identities, userId, asset, markets));
            if (position.marginMode() == CoreMarginMode.CROSS) {
                long[] totals =
                        cross.computeIfAbsent(instrument.settleAsset(), asset -> new long[2]);
                totals[0] = Math.addExact(totals[0], equityDelta);
                totals[1] = Math.addExact(totals[1], maintenance);
            }
        }
        for (PositionValuation value : values) {
            Position position = value.position();
            String asset = value.instrument().settleAsset();
            long wallet = wallets.get(asset);
            long equity, maintenance;
            if (position.marginMode() == CoreMarginMode.CROSS) {
                long[] totals = cross.get(asset);
                equity = Math.addExact(wallet, totals[0]);
                maintenance = totals[1];
            } else {
                equity = Math.addExact(position.positionMarginUnits(), value.equityDelta());
                maintenance = value.maintenance();
            }
            long ratio =
                    maintenance == 0
                            ? 0
                            : equity <= 0
                                    ? Long.MAX_VALUE
                                    : multiplyDivideCapped(maintenance, PPM, equity);
            result.add(
                    new CoreRiskSnapshotView(
                            userId,
                            value.instrument().instrumentId(),
                            position.marginMode(),
                            position.positionSide(),
                            asset,
                            position.signedQuantitySteps(),
                            position.entryPriceTicks(),
                            value.mark().markPriceTicks(),
                            value.notional(),
                            position.positionMarginUnits(),
                            value.mark().priceSequence(),
                            wallet,
                            equity,
                            value.pnl(),
                            value.maintenance(),
                            ratio,
                            CoreRiskStatus.of(ratio).name()));
        }
        result.sort(
                Comparator.comparingLong(CoreRiskSnapshotView::userId)
                        .thenComparing(CoreRiskSnapshotView::instrumentId)
                        // 排序时当前比较的查询结果行，最后按持仓腿的枚举顺序打破同用户同币对的顺序。
                        .thenComparingInt(value -> value.positionSide().ordinal()));
        return List.copyOf(result);
    }

    public static CoreAdlCandidateView adlCandidate(
            AccountBook accountBook,
            IdIndex identities,
            long userId,
            long positionKey,
            String asset,
            MarketInputs markets) {
        CoreGuards.rejectIf(userId <= 0 || markets == null, "ADL query Lane inputs are required");
        Position position = positionKey == 0 ? null : accountBook.position(positionKey);
        if (position == null) return null;
        CoreGuards.rejectStateIf(position.userId() != userId, "ADL query position route differs");
        MarkPrice mark = markets.mark(position.symbolId());
        CoreInstrument instrument = markets.instrument(position.symbolId());
        if (position.signedQuantitySteps() == 0
                || !identities.asset(position.assetId()).equals(asset)
                || mark == null
                || instrument == null
                || !(instrument.contractType().isPerpetual()
                        || instrument.contractType().isDelivery()
                        || instrument.contractType().isOption())
                || !instrument.settleAsset().equals(asset)) return null;
        long profit =
                CoreContractMath.pnlUnits(
                        instrument,
                        position.signedQuantitySteps(),
                        position.entryPriceTicks(),
                        mark.markPriceTicks());
        if (profit <= 0) return null;
        long notional =
                com.surprising.instrument.api.math.PerpetualContractMath.notionalUnits(
                        instrument.contractType(),
                        position.signedQuantitySteps(),
                        mark.markPriceTicks(),
                        instrument.notionalMultiplierUnits(),
                        instrument.priceTickUnits(),
                        instrument.settleScaleUnits());
        long margin =
                position.marginMode() == CoreMarginMode.ISOLATED
                        ? position.positionMarginUnits()
                        : totalBalance(accountBook, userId, asset, markets);
        long profitRate = ratio(profit, notional);
        long leverage = margin <= 0 ? Long.MAX_VALUE : ratio(notional, margin);
        long priority = multiplyDivideCapped(profitRate, leverage, PPM);
        return new CoreAdlCandidateView(
                userId,
                instrument.instrumentId(),
                asset,
                position.marginMode(),
                position.positionSide(),
                position.signedQuantitySteps(),
                position.entryPriceTicks(),
                mark.markPriceTicks(),
                mark.priceSequence(),
                notional,
                profit,
                margin,
                profitRate,
                leverage,
                priority);
    }

    public static void addAdlCandidate(
            ArrayList<CoreAdlCandidateView> candidates, CoreAdlCandidateView candidate, int limit) {
        int insertAt = java.util.Collections.binarySearch(candidates, candidate, ADL_ORDER);
        candidates.add(insertAt < 0 ? -insertAt - 1 : insertAt, candidate);
        if (candidates.size() > limit) candidates.removeLast();
    }

    public static List<CoreAdlCandidateView> mergeAdlCandidates(
            List<? extends List<CoreAdlCandidateView>> laneCandidates, int limit) {
        int[] cursors = new int[laneCandidates.size()];
        ArrayList<CoreAdlCandidateView> result = new ArrayList<>(limit);
        while (result.size() < limit) {
            int bestLane = -1;
            CoreAdlCandidateView best = null;
            for (int laneId = 0; laneId < laneCandidates.size(); laneId++) {
                List<CoreAdlCandidateView> lane = laneCandidates.get(laneId);
                if (cursors[laneId] >= lane.size()) continue;
                CoreAdlCandidateView candidate = lane.get(cursors[laneId]);
                if (best == null || ADL_ORDER.compare(candidate, best) < 0) {
                    best = candidate;
                    bestLane = laneId;
                }
            }
            if (bestLane < 0) break;
            result.add(best);
            cursors[bestLane]++;
        }
        return List.copyOf(result);
    }

    private static long crossWalletBalance(
            AccountBook accountBook,
            IdIndex identities,
            long userId,
            String asset,
            MarketInputs markets) {
        long wallet = totalBalance(accountBook, userId, asset, markets);
        if (accountBook.reservationCountForUser(userId) > OperationalQueries.MAX_INDEX_SCAN) {
            throw new QueryTooLargeException();
        }
        for (long positionKey : accountBook.positionKeysForUser(userId)) {
            Position position = accountBook.position(positionKey);
            if (position != null
                    && position.marginMode() == CoreMarginMode.ISOLATED
                    && identities.asset(position.assetId()).equals(asset)) {
                wallet = Math.subtractExact(wallet, position.positionMarginUnits());
            }
        }
        for (long orderId : accountBook.reservationIdsForUser(userId)) {
            OrderFundsReservation reservation = accountBook.reservation(orderId);
            Order order = accountBook.order(orderId);
            if (reservation != null
                    && order != null
                    && order.marginMode() == CoreMarginMode.ISOLATED
                    && identities.asset(reservation.assetId()).equals(asset)) {
                wallet = Math.subtractExact(wallet, reservation.reservedUnits());
            }
        }
        CoreGuards.rejectStateIf(wallet < 0, "isolated margin exceeds wallet balance");
        return wallet;
    }

    private static long totalBalance(
            AccountBook accountBook, long userId, String asset, MarketInputs markets) {
        Integer assetId = markets.assetIds.get(asset);
        AccountBalance balance = assetId == null ? null : accountBook.balance(userId, assetId);
        return balance == null ? 0 : Math.addExact(balance.availableUnits(), balance.lockedUnits());
    }

    private static long ratio(long numerator, long denominator) {
        return numerator <= 0 || denominator <= 0
                ? 0
                : multiplyDivideCapped(numerator, PPM, denominator);
    }

    private static long multiplyDivideCapped(long left, long right, long divisor) {
        try {
            return Math.multiplyExact(left, right) / divisor;
        } catch (ArithmeticException exception) {
            return Long.MAX_VALUE;
        }
    }

    /** 单个持仓在本次查询中的临时估值，先算并保留本仓盈亏、维持保证金和市值变化，再在用户内按结算资产合并全仓风险。 */
    private record PositionValuation(
            Position position,
            CoreInstrument instrument,
            MarkPrice mark,
            long pnl,
            long maintenance,
            long equityDelta,
            long notional) {}
}
