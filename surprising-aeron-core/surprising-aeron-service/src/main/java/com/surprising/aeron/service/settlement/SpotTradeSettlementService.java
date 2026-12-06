package com.surprising.aeron.service.settlement;

import com.surprising.aeron.model.CoreStateModels.CoreOrderStatus;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderSide;
import com.surprising.aeron.service.account.*;
import com.surprising.aeron.service.core.AccountBook;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.treasury.SystemFundsChange;
import com.surprising.aeron.support.math.*;
import exchange.core2.core.common.MatcherEventType;
import exchange.core2.core.common.MatcherResult.MatcherEvent;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import org.eclipse.collections.impl.map.mutable.primitive.*;

/** 下单步骤 4.4 的现货结算。构造约定：只提供静态现货结算入口，不允许单独创建工具实例。 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class SpotTradeSettlementService {
    static void applyLane(
            long takerOrderId,
            TradeSettlementPlan plan,
            AccountPartition lane,
            int laneId,
            AccountBook accountBook,
            CoreInstrument instrument,
            int baseAssetId,
            int quoteAssetId,
            SystemFundsChange systemFundsChange,
            long commitTimestamp,
            long commitPosition) {
        CoreGuards.rejectIf(
                plan == null
                        || systemFundsChange == null
                        || laneId < 0
                        || laneId >= accountBook.topology().accountLaneCount(),
                "invalid spot matcher settlement plan");
        Order localTaker = lane.order(takerOrderId);
        SpotSettlementAccumulator accumulator = lane.spotSettlementAccumulator();
        accumulator.reset(
                accountBook,
                lane,
                instrument,
                baseAssetId,
                quoteAssetId,
                commitTimestamp,
                commitPosition);
        try {
            for (int index = plan.firstMatcherEvent(laneId);
                    index >= 0;
                    index = plan.nextMatcherEvent(index, laneId)) {
                MatcherEvent match = plan.matcherEvent(index);
                if (match.eventType() != MatcherEventType.TRADE
                        || !plan.matcherEventTouchesLane(index, laneId, accountBook)) continue;
                if (localTaker != null) {
                    accumulator.apply(
                            takerOrderId, true, match.price(), match.size(), systemFundsChange);
                }
                Order maker = lane.order(match.matchedOrderId());
                if (maker != null) {
                    accumulator.apply(
                            maker.orderId(), false, match.price(), match.size(), systemFundsChange);
                }
            }
            accumulator.publish();
        } finally {
            accumulator.clear();
        }
        if (TradeSettlement.cancelImmediateTakerIfNeeded(
                        accountBook, lane, takerOrderId, commitTimestamp, commitPosition)
                != null) {
            releaseTerminalReservation(accountBook, lane, takerOrderId);
        }
    }

    static Order applyFill(
            AccountBook accountBook,
            AccountPartition lane,
            CoreInstrument instrument,
            Order order,
            long fillPriceTicks,
            long fillQuantitySteps,
            boolean taker,
            int baseAssetId,
            int quoteAssetId,
            SystemFundsChange systemFundsChange,
            long commitTimestamp,
            long commitPosition) {
        SpotSettlementAccumulator accumulator = lane.spotSettlementAccumulator();
        accumulator.reset(
                accountBook,
                lane,
                instrument,
                baseAssetId,
                quoteAssetId,
                commitTimestamp,
                commitPosition);
        try {
            accumulator.apply(
                    order.orderId(), taker, fillPriceTicks, fillQuantitySteps, systemFundsChange);
            accumulator.publish();
        } finally {
            accumulator.clear();
        }
        return lane.order(order.orderId());
    }

    /** 本 Lane 独占的多笔现货成交累加器。财务费用仍逐笔生成，最后先写余额再写订单和预留，清理不代替外层回滚。 */
    public static final class SpotSettlementAccumulator {
        private final LongObjectHashMap<SpotFillCursor> cursors = new LongObjectHashMap<>();
        private final LongObjectHashMap<IntObjectHashMap<SpotBalanceState>> balances =
                new LongObjectHashMap<>();
        private final java.util.ArrayDeque<SpotFillCursor> free = new java.util.ArrayDeque<>();
        private final java.util.ArrayDeque<IntObjectHashMap<SpotBalanceState>> freeBalanceMaps =
                new java.util.ArrayDeque<>();
        private final java.util.ArrayDeque<SpotBalanceState> freeBalanceStates =
                new java.util.ArrayDeque<>();
        private AccountBook accountBook;
        private AccountPartition lane;
        private CoreInstrument instrument;
        private int baseAssetId;
        private int quoteAssetId;
        private long commitTimestamp;
        private long commitPosition;

        void reset(
                AccountBook accountBook,
                AccountPartition lane,
                CoreInstrument instrument,
                int baseAssetId,
                int quoteAssetId,
                long commitTimestamp,
                long commitPosition) {
            this.accountBook = accountBook;
            this.lane = lane;
            this.instrument = instrument;
            this.baseAssetId = baseAssetId;
            this.quoteAssetId = quoteAssetId;
            this.commitTimestamp = commitTimestamp;
            this.commitPosition = commitPosition;
        }

        void apply(
                long orderId,
                boolean taker,
                long price,
                long quantity,
                SystemFundsChange systemFunds) {
            SpotFillCursor cursor = cursors.get(orderId);
            if (cursor == null) {
                Order order = TradeSettlement.requireOpen(lane, orderId);
                OrderFundsReservation reservation = lane.reservation(orderId);
                CoreGuards.rejectStateIf(
                        reservation == null || reservation.userId() != order.userId(),
                        "runtime spot reservation is missing");
                cursor = free.pollFirst();
                if (cursor == null) cursor = new SpotFillCursor();
                cursor.reset(
                        order,
                        reservation,
                        balanceState(order.userId(), baseAssetId),
                        balanceState(order.userId(), quoteAssetId));
                cursors.put(orderId, cursor);
            }
            cursor.apply(price, quantity, taker, systemFunds);
        }

        void publish() {
            balances.forEachKeyValue((userId, userBalances) ->
                    userBalances.forEachKeyValue(
                            (assetId, balance) -> balance.publish(accountBook, lane)));
            // 预留仍待结算时，更新预留会捕获余额后值， 因此必须先发布本轮余额，再发布订单及预留最终值。
            cursors.forEachKeyValue((orderId, cursor) -> cursor.publish(accountBook));
        }

        void clear() {
            cursors.forEachKeyValue((orderId, cursor) -> {
                cursor.clear();
                free.addFirst(cursor);
            });
            cursors.clear();
            balances.forEachKeyValue((userId, userBalances) -> {
                userBalances.forEachKeyValue(
                        (assetId, balanceState) -> freeBalanceStates.addFirst(balanceState));
                userBalances.clear();
                freeBalanceMaps.addFirst(userBalances);
            });
            balances.clear();
            accountBook = null;
            lane = null;
            instrument = null;
        }

        private SpotBalanceState balanceState(long userId, int assetId) {
            IntObjectHashMap<SpotBalanceState> userBalances = balances.get(userId);
            if (userBalances == null) {
                userBalances = freeBalanceMaps.pollFirst();
                if (userBalances == null) userBalances = new IntObjectHashMap<>();
                balances.put(userId, userBalances);
            }
            SpotBalanceState state = userBalances.get(assetId);
            if (state == null) {
                AccountBalance current = accountBook.balance(lane, userId, assetId);
                state = freeBalanceStates.pollFirst();
                if (state == null) state = new SpotBalanceState();
                state.reset(userId, assetId, current);
                userBalances.put(assetId, state);
            }
            return state;
        }

        /** 仅存活于本轮结算的单用户单资产余额标量后值，由该用户各订单共用。 */
        private static final class SpotBalanceState {
            private long userId;
            private int assetId;
            private boolean exists;
            private long available;
            private long locked;

            void reset(long userId, int assetId, AccountBalance current) {
                this.userId = userId;
                this.assetId = assetId;
                exists = current != null;
                available = current == null ? 0 : current.availableUnits();
                locked = current == null ? 0 : current.lockedUnits();
            }

            void publish(AccountBook accountBook, AccountPartition lane) {
                if (exists) accountBook.replaceBalance(lane, userId, assetId, available, locked);
                else
                    accountBook.putBalance(
                            lane, new AccountBalance(userId, assetId, available, locked));
            }
        }

        /** 本 Lane 一笔订单的连续成交游标，保存累计成交、费用及预留消耗，引用同用户共享余额后值。只在本轮租约内使用，清理后归还池。 */
        private final class SpotFillCursor {
            private Order originalOrder;
            private OrderFundsReservation originalReservation;
            private SpotBalanceState base;
            private SpotBalanceState quote;
            private long executed;
            private long remaining;
            private long cumulativeFee;
            private long executedValueHigh, executedValueLow;
            private long consumed;
            private long fills;

            void reset(
                    Order order,
                    OrderFundsReservation reservation,
                    SpotBalanceState base,
                    SpotBalanceState quote) {
                originalOrder = order;
                originalReservation = reservation;
                this.base = base;
                this.quote = quote;
                executed = order.executedQuantitySteps();
                remaining = order.remainingQuantitySteps();
                cumulativeFee = order.cumulativeFeeUnits();
                executedValueHigh = order.executedValueHigh();
                executedValueLow = order.executedValueLow();
                consumed = reservation.consumedUnits();
                fills = 0;
            }

            void apply(long price, long quantity, boolean taker, SystemFundsChange systemFunds) {
                CoreGuards.rejectIf(
                        price <= 0 || quantity <= 0 || quantity > remaining,
                        "invalid runtime spot fill");
                long quoteUnits = CoreContractMath.spotQuoteUnits(instrument, price, quantity);
                long baseUnits = CoreContractMath.spotBaseUnits(instrument, quantity);
                long feeRate =
                        taker ? originalOrder.takerFeeRatePpm() : originalOrder.makerFeeRatePpm();
                long feeDelta =
                        CoreContractMath.feeDeltaUnits(instrument, price, quantity, feeRate);
                int debitAssetId =
                        originalOrder.side() == CoreOrderSide.BUY ? quoteAssetId : baseAssetId;
                CoreGuards.rejectStateIf(
                        originalReservation.assetId() != debitAssetId,
                        "spot fill debit asset does not match reservation");
                long reservationDebit;
                if (originalOrder.side() == CoreOrderSide.BUY) {
                    reservationDebit =
                            Math.addExact(quoteUnits, Math.max(0, Math.negateExact(feeDelta)));
                    quote.locked = Math.subtractExact(quote.locked, quoteUnits);
                    if (feeDelta < 0)
                        quote.locked = Math.subtractExact(quote.locked, Math.negateExact(feeDelta));
                    else if (feeDelta > 0)
                        quote.available =
                                creditAvailable(
                                        quote.available,
                                        quote.locked,
                                        feeDelta,
                                        quoteAssetId,
                                        systemFunds);
                    base.available =
                            creditAvailable(
                                    base.available,
                                    base.locked,
                                    baseUnits,
                                    baseAssetId,
                                    systemFunds);
                } else {
                    reservationDebit = baseUnits;
                    base.locked = Math.subtractExact(base.locked, baseUnits);
                    quote.available =
                            applyQuoteProceeds(
                                    quote.available,
                                    quote.locked,
                                    quoteUnits,
                                    feeDelta,
                                    quoteAssetId,
                                    systemFunds);
                }
                CoreGuards.rejectStateIf(
                        base.available < 0
                                || base.locked < 0
                                || quote.available < 0
                                || quote.locked < 0,
                        "runtime spot fill balance would become negative");
                consumed = Math.addExact(consumed, reservationDebit);
                long maxConsumed =
                        Math.addExact(
                                originalReservation.consumedUnits(),
                                originalReservation.reservedUnits());
                CoreGuards.rejectStateIf(
                        consumed > maxConsumed, "runtime spot reservation was over-consumed");
                executed = Math.addExact(executed, quantity);
                remaining = Math.subtractExact(remaining, quantity);
                cumulativeFee = Math.addExact(cumulativeFee, Math.negateExact(feeDelta));
                executedValueHigh =
                        com.surprising.aeron.protocol.OrderExecutionValue.addHigh(
                                executedValueHigh, executedValueLow, price, quantity);
                executedValueLow =
                        com.surprising.aeron.protocol.OrderExecutionValue.addLow(
                                executedValueLow, price, quantity);
                fills = Math.incrementExact(fills);
                systemFunds.addFee(quoteAssetId, Math.negateExact(feeDelta));
            }

            void publish(AccountBook state) {
                if (fills == 0) return;
                CoreOrderStatus status =
                        remaining == 0 ? CoreOrderStatus.FILLED : CoreOrderStatus.OPEN;
                long feeDelta =
                        Math.subtractExact(cumulativeFee, originalOrder.cumulativeFeeUnits());
                state.updateReservationInLane(
                        lane,
                        originalOrder.orderId(),
                        consumed,
                        originalReservation.releasedUnits(),
                        remaining != 0);
                Order nextOrder =
                        state.updateOrderInLane(
                                lane,
                                originalOrder.orderId(),
                                executed,
                                remaining,
                                feeDelta,
                                executedValueHigh,
                                executedValueLow,
                                status,
                                Math.addExact(originalOrder.revision(), fills),
                                commitTimestamp,
                                commitPosition);
                state.advanceUserRevision(lane, originalOrder.userId(), fills);
                if (nextOrder.canceled()) {
                    long releaseUnits =
                            state.releaseTerminalReservationInLane(
                                    lane, nextOrder, originalReservation);
                    if (releaseUnits > 0) state.advanceUserRevision(lane, nextOrder.userId());
                }
            }

            void clear() {
                originalOrder = null;
                originalReservation = null;
                base = null;
                quote = null;
                fills = 0;
            }
        }
    }

    private static long applyQuoteProceeds(
            long available,
            long locked,
            long quoteUnits,
            long feeDelta,
            int quoteAssetId,
            SystemFundsChange systemFundsChange) {
        if (feeDelta >= 0) {
            long credited =
                    creditAvailable(available, locked, quoteUnits, quoteAssetId, systemFundsChange);
            return creditAvailable(credited, locked, feeDelta, quoteAssetId, systemFundsChange);
        }
        long netQuoteDelta = quoteUnits + feeDelta;
        return netQuoteDelta >= 0
                ? creditAvailable(available, locked, netQuoteDelta, quoteAssetId, systemFundsChange)
                : Math.addExact(available, netQuoteDelta);
    }

    static long creditAvailable(
            long available,
            long locked,
            long creditUnits,
            int assetId,
            SystemFundsChange systemFundsChange) {
        CoreGuards.rejectIf(creditUnits < 0, "spot credit units must be non-negative");
        if (creditUnits == 0) return available;
        long maxAvailable = Long.MAX_VALUE - locked;
        long headroom = available >= maxAvailable ? 0L : maxAvailable - available;
        long credited = Math.min(creditUnits, headroom);
        long overflow = creditUnits - credited;
        if (overflow > 0) systemFundsChange.addClearing(assetId, overflow);
        return available + credited;
    }

    static void releaseTerminalReservation(
            AccountBook accountBook, AccountPartition lane, long orderId) {
        TradeSettlement.releaseCanceledReservation(accountBook, lane, lane.order(orderId));
    }
}
