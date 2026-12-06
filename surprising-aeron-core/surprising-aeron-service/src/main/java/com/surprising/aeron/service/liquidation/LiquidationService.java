package com.surprising.aeron.service.liquidation;

import com.surprising.aeron.exception.CoreStateRejectedException;
import com.surprising.aeron.model.CoreLiquidationState;
import com.surprising.aeron.model.CoreStateModels.CoreRiskStatus;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.account.*;
import com.surprising.aeron.service.core.AccountBook;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.market.MarkPrice;
import com.surprising.aeron.service.matcher.OrderBookEngine.CancellationOrder;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.position.Position;
import com.surprising.aeron.service.risk.*;
import com.surprising.aeron.service.treasury.*;
import com.surprising.aeron.support.math.*;
import java.util.Collection;
import java.util.List;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class LiquidationService {
    public static ExecutionWork beginExecution(
            ExecutionWork reuse,
            ExecuteLiquidationCommand command,
            Collection<CancellationOrder> canceledOrders,
            long nextCursorOrderId,
            AccountBook accountBook,
            IdIndex identities) {
        CoreGuards.rejectIf(
                command == null
                        || accountBook == null
                        || identities == null
                        || nextCursorOrderId < 0
                        || !accountBook.productLine().isDerivative(),
                "invalid liquidation account stage");
        accountBook.assertOwner();
        ExecutionWork work = reuse == null || !reuse.reusable() ? new ExecutionWork() : reuse;
        long laneMask =
                work.prepare(command, canceledOrders, nextCursorOrderId, accountBook, identities);
        accountBook.dispatchControlLanes(laneMask, work);
        return work;
    }

    /**
     * Matcher 撤单前的账户前置检查，随命令槽复用数组。Owner 准备动作路由，所属 Lane 读取强平、持仓和风险事实并写结果字节。Owner
     * 收到完成位后才可选择要撤单的动作，回收时释放本次引用。
     */
    public static final class ExecutionCheck implements java.util.function.IntFunction<Object> {
        private static final byte CHECK_LANE = 0, EXECUTABLE = 1, OBSOLETE = 2, STALE_PRICE = 3;
        private RiskScanner.LiquidationOrder[] liquidations = new RiskScanner.LiquidationOrder[4];
        private int[] laneIds = new int[4];
        private ExecuteLiquidationCommand singleCommand;
        private ExecuteLiquidationBatchCommand batchCommand;
        private IdIndex identities;
        private byte[] results = new byte[4];
        private AccountBook accountBook;
        private int count;
        private long laneMask;
        private boolean dispatched, done;

        public void prepare(
                ExecuteLiquidationCommand command, AccountBook accountBook, IdIndex identities) {
            initialize(accountBook, identities, 1);
            singleCommand = command;
            prepareAction(0, command.liquidationId());
        }

        public void prepare(
                ExecuteLiquidationBatchCommand command,
                AccountBook accountBook,
                IdIndex identities) {
            initialize(accountBook, identities, command.actions().size());
            batchCommand = command;
            for (int index = 0; index < count; index++) {
                var action = command.actions().get(index);
                prepareAction(index, action.liquidationId());
            }
        }

        private void initialize(AccountBook accountBook, IdIndex identities, int count) {
            accountBook.assertOwner();
            CoreGuards.rejectStateIf(
                    this.accountBook != null, "liquidation checks already prepared");
            if (count > results.length) {
                int capacity = Math.max(count, Math.multiplyExact(results.length, 2));
                liquidations = new RiskScanner.LiquidationOrder[capacity];
                laneIds = new int[capacity];
                results = new byte[capacity];
            }
            this.accountBook = accountBook;
            this.identities = identities;
            this.count = count;
            laneMask = 0;
            dispatched = done = false;
        }

        private void prepareAction(int index, long liquidationId) {
            results[index] = OBSOLETE;
            laneIds[index] = -1;
            var route = accountBook.liquidationRoute(liquidationId);
            long userId = route == null ? 0 : route.userId();
            if (userId == 0) return;
            laneIds[index] = accountBook.topology().accountLaneId(userId);
            results[index] = CHECK_LANE;
            laneMask |= 1L << laneIds[index];
        }

        public boolean prepared() {
            return accountBook != null;
        }

        public boolean poll() {
            if (done) return true;
            accountBook.assertOwner();
            if (laneMask == 0) {
                done = true;
                return true;
            }
            if (!dispatched) {
                accountBook.dispatchControlLanes(laneMask, this);
                dispatched = true;
            }
            if (!accountBook.pollControlLanes()) return false;
            done = true;
            return true;
        }

        @Override
        public Object apply(int laneId) {
            for (int index = 0; index < count; index++) {
                if (laneIds[index] != laneId || results[index] != CHECK_LANE) continue;
                if (singleCommand != null) {
                    checkAction(
                            index,
                            singleCommand.liquidationId(),
                            singleCommand.triggerPriceSequence(),
                            singleCommand.executionPriceTicks(),
                            singleCommand.cursorOrderId());
                } else {
                    var action = batchCommand.actions().get(index);
                    checkAction(
                            index,
                            action.liquidationId(),
                            action.triggerPriceSequence(),
                            action.executionPriceTicks(),
                            action.cursorOrderId());
                }
            }
            return null;
        }

        private void checkAction(
                int index,
                long liquidationId,
                long priceSequence,
                long executionPriceTicks,
                long cursor) {
            RiskScanner.LiquidationOrder value = accountBook.liquidation(liquidationId);
            liquidations[index] = value;
            if (value == null
                    || (value.status() != CoreLiquidationState.Status.PLANNED
                            && value.status() != CoreLiquidationState.Status.ORDERED)) {
                results[index] = OBSOLETE;
                return;
            }
            if (value.status() == CoreLiquidationState.Status.PLANNED && cursor != 0
                    || value.status() == CoreLiquidationState.Status.ORDERED
                            && cursor != value.nextCancelOrderId())
                throw new CoreStateRejectedException(
                        "LIQUIDATION_CURSOR_CONFLICT", "liquidation cursor does not match state");
            MarkPrice mark = accountBook.markPrice(value.symbolId());
            if (mark == null
                    || mark.priceSequence() != value.triggerPriceSequence()
                    || priceSequence > 0 && priceSequence != value.triggerPriceSequence()
                    || executionPriceTicks != mark.markPriceTicks()) {
                results[index] = STALE_PRICE;
                return;
            }
            CoreInstrument instrument =
                    accountBook.instrument(identities.instrumentId(value.symbolId()));
            if (instrument == null
                    || !RiskMarginCalculator.canLiquidate(
                            instrument.contractType(), value.signedQuantitySteps())) {
                results[index] = OBSOLETE;
                return;
            }
            long positionKey =
                    identities.findPositionKeyValueInLane(
                            accountBook.currentLaneCommandScope(),
                            value.userId(),
                            instrument,
                            value.positionSide());
            results[index] =
                    positionKey != 0
                                    && LiquidationService.executable(
                                            accountBook, value, instrument, positionKey)
                            ? EXECUTABLE
                            : OBSOLETE;
        }

        public RiskScanner.LiquidationOrder liquidation(int index) {
            requireResult(index);
            return liquidations[index];
        }

        public boolean cancelsOrders(int index) {
            requireResult(index);
            return results[index] == EXECUTABLE;
        }

        public boolean executable(int index) {
            requireResult(index);
            if (results[index] == STALE_PRICE)
                throw new CoreStateRejectedException(
                        "STALE_MARK_PRICE", "liquidation mark price changed");
            return results[index] == EXECUTABLE;
        }

        private void requireResult(int index) {
            CoreGuards.rejectStateIf(
                    !done || index < 0 || index >= count, "liquidation Lane check is not complete");
        }

        public void clearReferences() {
            java.util.Arrays.fill(liquidations, 0, count, null);
            singleCommand = null;
            batchCommand = null;
            accountBook = null;
            identities = null;
            count = 0;
            laneMask = 0;
            dispatched = done = false;
        }
    }

    /** 批量执行中的一笔账户步骤，直接保留原动作、Matcher 撤单回执及下一撤单游标。 */
    public record ExecutionRequest(
            ExecuteLiquidationBatchAction action,
            Collection<CancellationOrder> canceledOrders,
            long nextCursorOrderId) {
        public ExecutionRequest {
            CoreGuards.rejectIf(
                    action == null || nextCursorOrderId < 0, "invalid liquidation batch request");
        }
    }

    public static java.util.function.BooleanSupplier beginExecutionBatch(
            List<ExecutionRequest> requests,
            long liquidationFeeRatePpm,
            AccountBook accountBook,
            IdIndex identities) {
        CoreGuards.rejectIf(
                requests == null || requests.isEmpty() || accountBook == null || identities == null,
                "invalid liquidation execution batch");
        accountBook.assertOwner();
        BatchExecutionStage[] stages = new BatchExecutionStage[requests.size()];
        long laneMask = 0;
        int[] laneIds = new int[requests.size()];
        for (int index = 0; index < requests.size(); index++) {
            var route = accountBook.liquidationRoute(requests.get(index).action().liquidationId());
            if (route == null)
                throw new CoreStateRejectedException(
                        "LIQUIDATION_NOT_FOUND", "liquidation route is missing");
            laneIds[index] = accountBook.topology().accountLaneId(route.userId());
            laneMask |= 1L << laneIds[index];
        }
        accountBook.dispatchControlLanes(
                laneMask,
                lane -> {
                    for (int index = 0; index < stages.length; index++) {
                        if (laneIds[index] != lane) continue;
                        var request = requests.get(index);
                        var action = request.action();
                        stages[index] = new BatchExecutionStage();
                        stages[index].execute(
                                action.liquidationId(),
                                action.triggerPriceSequence(),
                                action.executionPriceTicks(),
                                liquidationFeeRatePpm,
                                action.cursorOrderId(),
                                request.canceledOrders(),
                                request.nextCursorOrderId(),
                                accountBook,
                                identities);
                    }
                    return null;
                });
        return new BatchFinancialWork(accountBook, stages);
    }

    /** 一批独立强平账户步骤的资金交接续步。各 Lane 各写自己的结果，Owner 收集后把资金差额交账本逐项应用，账本完成后才一次提交本批全局修订号。 */
    private static final class BatchFinancialWork extends SystemLedgerCommand
            implements java.util.function.BooleanSupplier {
        private final BatchExecutionStage[] stages;
        private boolean done;

        private BatchFinancialWork(AccountBook accountBook, BatchExecutionStage[] stages) {
            initializeLedgerCommand(accountBook);
            this.stages = stages;
        }

        @Override
        public boolean getAsBoolean() {
            if (done) return true;
            if (!accountBook.pollControlLanes()) return false;
            long revisionDelta = 0;
            for (int index = 0; index < stages.length; index++) {
                BatchExecutionStage stage = stages[index];
                if (stage.liquidated)
                    accountBook.recordUserSettlementChanges(
                            stage.userId, stage.assetId, stage.positionKey);
                revisionDelta = Math.addExact(revisionDelta, stage.canceledOrdersApplied ? 2 : 1);
            }
            Math.addExact(accountBook.revision(), revisionDelta);
            accountBook.dispatchLedgerCommand(this);
            accountBook.setMetadata(
                    accountBook.productLine(),
                    Math.addExact(accountBook.revision(), revisionDelta));
            done = true;
            return true;
        }

        @Override
        protected void applyLedger(SystemFunds ledger) {
            for (BatchExecutionStage stage : stages) stage.applyLedger(ledger);
        }
    }

    /** 一笔强平在所属账户 Lane 内完成校验、撤单解冻及平仓，保留 Owner 所需身份和撤单标记、账本所需两项金额。 */
    private static final class BatchExecutionStage {
        private boolean canceledOrdersApplied;
        private long userId;
        private int assetId;
        private long positionKey;
        private boolean liquidated;
        private long insuranceDelta, deficitUnits;

        private void execute(
                long liquidationId,
                long triggerPriceSequence,
                long executionPriceTicks,
                long liquidationFeeRatePpm,
                long cursorOrderId,
                Collection<CancellationOrder> canceledOrders,
                long nextCursorOrderId,
                AccountBook accountBook,
                IdIndex identities) {
            liquidated = false;
            CoreGuards.rejectIf(
                    !accountBook.productLine().isDerivative(),
                    "liquidation requires derivative product");
            RiskScanner.LiquidationOrder liquidation = accountBook.liquidation(liquidationId);
            if (liquidation == null) {
                throw new CoreStateRejectedException(
                        "LIQUIDATION_NOT_FOUND", "liquidation plan does not exist");
            }
            boolean advance = nextCursorOrderId != 0;
            if (advance) {
                if (liquidation.status() == CoreLiquidationState.Status.ORDERED
                        && liquidation.nextCancelOrderId() != cursorOrderId) {
                    throw new CoreStateRejectedException(
                            "LIQUIDATION_CURSOR_CONFLICT",
                            "liquidation cancellation cursor does not match state");
                }
            } else {
                if (liquidation.status() != CoreLiquidationState.Status.PLANNED
                        && liquidation.status() != CoreLiquidationState.Status.ORDERED) {
                    throw new CoreStateRejectedException(
                            "LIQUIDATION_STATE_CONFLICT", "liquidation is not planned");
                }
                validatePrice(accountBook, liquidation, triggerPriceSequence, executionPriceTicks);
            }
            boolean hasCancellations = canceledOrders != null && !canceledOrders.isEmpty();
            if (hasCancellations) {
                for (var order : canceledOrders) {
                    CoreGuards.rejectIf(
                            order == null || order.userId() != liquidation.userId(),
                            "liquidation cancellation must belong to its account");
                }
            }
            CoreInstrument instrument =
                    advance
                            ? null
                            : accountBook.instrument(
                                    identities.instrumentId(liquidation.symbolId()));
            AccountPartition scoped = accountBook.currentLaneCommandScope();
            long positionKey =
                    instrument == null
                            ? 0
                            : scoped == null
                                    ? identities.findPositionKeyValue(
                                            liquidation.userId(),
                                            instrument,
                                            liquidation.positionSide())
                                    : identities.findPositionKeyValueInLane(
                                            scoped,
                                            liquidation.userId(),
                                            instrument,
                                            liquidation.positionSide());
            Position position =
                    scoped == null || positionKey == 0 ? null : scoped.position(positionKey);
            int assetId =
                    instrument == null
                            ? 0
                            : scoped == null
                                    ? identities.assetId(instrument.settleAsset())
                                    : position == null ? 0 : position.assetId();
            CoreGuards.rejectStateIf(
                    position != null && !identities.asset(assetId).equals(instrument.settleAsset()),
                    "liquidation position settlement asset differs from instrument");
            this.userId = liquidation.userId();
            this.assetId = assetId;
            this.positionKey = positionKey;
            boolean obsolete =
                    !advance && !executable(accountBook, liquidation, instrument, positionKey);
            canceledOrdersApplied = !obsolete && hasCancellations;
            if (canceledOrdersApplied)
                for (var canceledOrder : canceledOrders) {
                    long orderId = canceledOrder.orderId();
                    Order order = accountBook.order(orderId);
                    CoreGuards.rejectIf(
                            order == null
                                    || order.userId() != liquidation.userId()
                                    || order.canceled()
                                    || order.remainingQuantitySteps() == 0,
                            "runtime liquidation cancellation requires open orders");
                    OrderFundsReservation reservation = accountBook.reservation(orderId);
                    if (reservation == null)
                        throw new IllegalStateException(
                                "runtime liquidation reservation is missing: " + orderId);
                    accountBook.cancelOrder(
                            orderId, liquidation.userId(), reservation.reservedUnits());
                }
            if (obsolete) {
                accountBook.replaceLiquidation(
                        copy(liquidation, 0, 0, 0, CoreLiquidationState.Status.CANCELED, 0));
                accountBook.advanceUserRevision(liquidation.userId());
                return;
            }
            if (advance) {
                accountBook.replaceLiquidation(
                        new RiskScanner.LiquidationOrder(
                                liquidation.liquidationId(),
                                liquidation.userId(),
                                liquidation.symbolId(),
                                liquidation.marginMode(),
                                liquidation.positionSide(),
                                liquidation.instrument(),
                                liquidation.triggerPriceSequence(),
                                liquidation.signedQuantitySteps(),
                                liquidation.closeQuantitySteps(),
                                liquidation.deficitUnits(),
                                liquidation.executionPriceTicks(),
                                liquidation.liquidationFeeRatePpm(),
                                liquidation.liquidationFeeUnits(),
                                CoreLiquidationState.Status.ORDERED,
                                nextCursorOrderId));
                return;
            }
            executeAccountLiquidation(
                    executionPriceTicks,
                    liquidationFeeRatePpm,
                    accountBook,
                    liquidation,
                    instrument);
        }

        private void executeAccountLiquidation(
                long executionPriceTicks,
                long liquidationFeeRatePpm,
                AccountBook accountBook,
                RiskScanner.LiquidationOrder liquidation,
                CoreInstrument instrument) {
            Position position = accountBook.position(positionKey);
            AccountBalance balance = accountBook.balance(liquidation.userId(), assetId);
            CoreGuards.rejectStateIf(
                    position == null || balance == null,
                    "runtime liquidation entities are missing");
            long currentAbs = Math.absExact(position.signedQuantitySteps());
            long closeQuantity = liquidation.closeQuantitySteps();
            long remainingAbs = Math.subtractExact(currentAbs, closeQuantity);
            long releasedMargin =
                    position.positionMarginUnits() == 0
                            ? 0
                            : com.surprising.instrument.api.math.PerpetualContractMath
                                    .proportionalUnits(
                                            position.positionMarginUnits(),
                                            closeQuantity,
                                            currentAbs);
            long signedCloseQuantity =
                    position.signedQuantitySteps() > 0
                            ? closeQuantity
                            : Math.negateExact(closeQuantity);
            long pnl =
                    instrument.contractType().isOption()
                            ? OptionContractMath.optionMarketValueUnits(
                                    instrument, signedCloseQuantity, executionPriceTicks)
                            : CoreContractMath.pnlUnits(
                                    instrument,
                                    signedCloseQuantity,
                                    position.entryPriceTicks(),
                                    executionPriceTicks);
            long feeDue =
                    Math.negateExact(
                            CoreContractMath.feeDeltaUnits(
                                    instrument,
                                    executionPriceTicks,
                                    closeQuantity,
                                    liquidationFeeRatePpm));
            long available = balance.availableUnits();
            long locked = balance.lockedUnits();
            long appliedPnl;
            long collectedFee;
            if (liquidation.marginMode() == CoreMarginMode.ISOLATED) {
                if (pnl < 0) {
                    long consumedMargin = Math.min(releasedMargin, Math.negateExact(pnl));
                    long remainingMargin = Math.subtractExact(releasedMargin, consumedMargin);
                    locked = Math.subtractExact(locked, releasedMargin);
                    available = Math.addExact(available, remainingMargin);
                    appliedPnl = Math.negateExact(consumedMargin);
                    collectedFee = Math.min(feeDue, remainingMargin);
                } else {
                    locked = Math.subtractExact(locked, releasedMargin);
                    available = Math.addExact(available, Math.addExact(releasedMargin, pnl));
                    appliedPnl = pnl;
                    collectedFee = Math.min(feeDue, Math.addExact(releasedMargin, pnl));
                }
                available = Math.subtractExact(available, collectedFee);
            } else {
                locked = Math.subtractExact(locked, releasedMargin);
                available = Math.addExact(available, releasedMargin);
                if (pnl >= 0) {
                    available = Math.addExact(available, pnl);
                    appliedPnl = pnl;
                } else {
                    long debit = Math.min(available, Math.negateExact(pnl));
                    available = Math.subtractExact(available, debit);
                    appliedPnl = Math.negateExact(debit);
                }
                collectedFee = Math.min(available, feeDue);
                available = Math.subtractExact(available, collectedFee);
            }
            AccountBalance nextBalance =
                    new AccountBalance(balance.userId(), balance.assetId(), available, locked);
            long uncovered =
                    pnl < 0
                            ? Math.subtractExact(
                                    Math.negateExact(pnl),
                                    Math.negateExact(Math.min(0, appliedPnl)))
                            : 0;
            long nextQuantity =
                    remainingAbs == 0
                            ? 0
                            : position.signedQuantitySteps() > 0
                                    ? remainingAbs
                                    : Math.negateExact(remainingAbs);
            long nextEntryValue =
                    remainingAbs == 0
                            ? 0
                            : com.surprising.instrument.api.math.PerpetualContractMath
                                    .proportionalUnits(
                                            position.entryValueTicks(), remainingAbs, currentAbs);
            Position nextPosition =
                    new Position(
                            position.userId(),
                            position.symbolId(),
                            position.assetId(),
                            position.marginMode(),
                            position.positionSide(),
                            position.instrument(),
                            nextQuantity,
                            remainingAbs == 0 ? 0 : position.entryPriceTicks(),
                            nextEntryValue,
                            Math.addExact(
                                    position.realizedPnlUnits(),
                                    instrument.contractType().isOption() ? 0 : pnl),
                            Math.subtractExact(position.positionMarginUnits(), releasedMargin));
            long insuranceDelta = Math.addExact(Math.negateExact(appliedPnl), collectedFee);
            CoreLiquidationState.Status nextStatus =
                    uncovered > 0
                            ? CoreLiquidationState.Status.INSURANCE_REQUIRED
                            : CoreLiquidationState.Status.COMPLETED;
            accountBook.replaceBalance(nextBalance);
            accountBook.replacePosition(positionKey, nextPosition);
            accountBook.replaceLiquidation(
                    copy(
                            liquidation,
                            uncovered,
                            executionPriceTicks,
                            liquidationFeeRatePpm,
                            nextStatus,
                            collectedFee));
            accountBook.advanceUserRevision(liquidation.userId());
            // 所属 Lane 保存实际两项金额，Owner 收齐账户完成位后交原账本消费。
            this.insuranceDelta = insuranceDelta;
            this.deficitUnits = uncovered;
            this.liquidated = true;
        }

        private void applyLedger(SystemFunds ledger) {
            if (!liquidated) return;
            long nextInsurance = Math.addExact(ledger.insurance(assetId), insuranceDelta);
            long nextDeficit = Math.addExact(ledger.insuranceDeficit(assetId), deficitUnits);
            long nextClearing = Math.addExact(ledger.clearingPnl(assetId), deficitUnits);
            ledger.setInsurance(assetId, nextInsurance, nextDeficit);
            ledger.setClearingPnl(assetId, nextClearing);
        }
    }

    /** 单笔强平命令槽的可复用续步：派发账户步骤，Owner 收集账户资金回执后派发账本，等账本完成才增加全局修订号。 */
    public static final class ExecutionWork extends SystemLedgerCommand
            implements java.util.function.BooleanSupplier, java.util.function.IntFunction<Object> {
        private BatchExecutionStage stage;
        private ExecuteLiquidationCommand command;
        private Collection<CancellationOrder> canceledOrders;
        private long nextCursorOrderId;
        private IdIndex identities;
        private boolean done;

        private long prepare(
                ExecuteLiquidationCommand command,
                Collection<CancellationOrder> canceledOrders,
                long nextCursorOrderId,
                AccountBook accountBook,
                IdIndex identities) {
            initializeLedgerCommand(accountBook);
            this.command = command;
            this.canceledOrders = canceledOrders;
            this.nextCursorOrderId = nextCursorOrderId;
            this.identities = identities;
            var route = accountBook.liquidationRoute(command.liquidationId());
            long userId =
                    route == null
                            ? accountBook.liquidation(command.liquidationId()).userId()
                            : route.userId();
            this.done = false;
            return accountBook.topology().accountLaneMask(userId);
        }

        @Override
        public Object apply(int ignored) {
            if (stage == null) stage = new BatchExecutionStage();
            stage.execute(
                    command.liquidationId(),
                    command.triggerPriceSequence(),
                    command.executionPriceTicks(),
                    command.liquidationFeeRatePpm(),
                    command.cursorOrderId(),
                    canceledOrders,
                    nextCursorOrderId,
                    accountBook,
                    identities);
            return null;
        }

        @Override
        public boolean getAsBoolean() {
            if (done) return true;
            if (!accountBook.pollControlLanes()) return false;
            if (stage.liquidated)
                accountBook.recordUserSettlementChanges(
                        stage.userId, stage.assetId, stage.positionKey);
            Math.addExact(accountBook.revision(), stage.canceledOrdersApplied ? 2 : 1);
            accountBook.dispatchLedgerCommand(this);
            accountBook.setMetadata(
                    accountBook.productLine(),
                    Math.addExact(accountBook.revision(), stage.canceledOrdersApplied ? 2 : 1));
            done = true;
            return true;
        }

        @Override
        protected void applyLedger(SystemFunds ledger) {
            stage.applyLedger(ledger);
        }

        public void clearReferences() {
            command = null;
            canceledOrders = null;
            identities = null;
            nextCursorOrderId = 0;
            done = false;
        }
    }

    private static boolean executable(
            AccountBook accountBook,
            RiskScanner.LiquidationOrder liquidation,
            CoreInstrument instrument,
            long positionKey) {
        if (instrument == null
                || !RiskMarginCalculator.canLiquidate(
                        instrument.contractType(), liquidation.signedQuantitySteps())) return false;
        if (positionKey == 0) return false;
        Position position = accountBook.position(positionKey);
        RiskMarginCalculator.Snapshot risk = accountBook.riskSnapshot(positionKey);
        return position != null
                && position.instrument() == liquidation.instrument()
                && position.marginMode() == liquidation.marginMode()
                && position.signedQuantitySteps() == liquidation.signedQuantitySteps()
                && risk != null
                && risk.priceSequence() == liquidation.triggerPriceSequence()
                && risk.status() == CoreRiskStatus.LIQUIDATION;
    }

    private static void validatePrice(
            AccountBook accountBook,
            RiskScanner.LiquidationOrder liquidation,
            long triggerPriceSequence,
            long executionPriceTicks) {
        MarkPrice mark = accountBook.markPrice(liquidation.symbolId());
        if (mark == null
                || mark.priceSequence() != liquidation.triggerPriceSequence()
                || triggerPriceSequence > 0
                        && triggerPriceSequence != liquidation.triggerPriceSequence()
                || executionPriceTicks != mark.markPriceTicks()) {
            throw new CoreStateRejectedException(
                    "STALE_MARK_PRICE", "liquidation mark price changed");
        }
    }

    private static RiskScanner.LiquidationOrder copy(
            RiskScanner.LiquidationOrder current,
            long deficit,
            long priceTicks,
            long feeRatePpm,
            CoreLiquidationState.Status status,
            long feeUnits) {
        return new RiskScanner.LiquidationOrder(
                current.liquidationId(),
                current.userId(),
                current.symbolId(),
                current.marginMode(),
                current.positionSide(),
                current.instrument(),
                current.triggerPriceSequence(),
                current.signedQuantitySteps(),
                current.closeQuantitySteps(),
                deficit,
                priceTicks,
                feeRatePpm,
                feeUnits,
                status,
                0);
    }

    public static ResolutionWork beginResolution(
            ResolutionWork reuse,
            ResolveLiquidationCommand command,
            AccountBook accountBook,
            IdIndex identities,
            Iterable<Long> candidateIds) {
        CoreGuards.rejectIf(
                command == null
                        || accountBook == null
                        || identities == null
                        || !accountBook.productLine().isDerivative(),
                "invalid liquidation resolution apply");
        accountBook.assertOwner();
        var route = accountBook.liquidationRoute(command.liquidationId());
        if (route == null)
            throw new CoreStateRejectedException(
                    "LIQUIDATION_NOT_FOUND", "liquidation route is missing");
        CoreInstrument instrument = accountBook.requireInstrument(route.instrumentId());
        int assetId = identities.assetId(instrument.settleAsset());
        ResolutionWork work = reuse == null || !reuse.reusable() ? new ResolutionWork() : reuse;
        work.sourceUserId = route.userId();
        work.prepare(accountBook, command, assetId);
        work.prepareClaimReads(candidateIds, identities);
        return work;
    }

    /** 命令槽复用的强平补亏续步，按索赔读取、账本预算及记账、源账户更新的顺序推进。 */
    public static final class ResolutionWork extends SystemLedgerCommand
            implements java.util.function.BooleanSupplier, java.util.function.IntFunction<Object> {
        private ResolveLiquidationCommand command;
        private RiskScanner.LiquidationOrder liquidation, nextLiquidation;
        private int assetId;
        private boolean done, accountsDispatched;
        private long sourceUserId;
        private boolean capturingClaims;
        private long[] claimIds = new long[4];
        private int[] claimLanes = new int[4];
        private RiskScanner.LiquidationOrder[] claimReceipts = new RiskScanner.LiquidationOrder[4];
        private int claimCount;

        private void prepare(
                AccountBook accountBook, ResolveLiquidationCommand command, int assetId) {
            initializeLedgerCommand(accountBook);
            accountBook.requireRevisionCapacity();
            this.command = command;
            this.assetId = assetId;
            liquidation = nextLiquidation = null;
            done = accountsDispatched = capturingClaims = false;
        }

        private void prepareClaimReads(Iterable<Long> candidateIds, IdIndex identities) {
            claimCount = 0;
            long readMask = accountBook.topology().accountLaneMask(sourceUserId);
            if (command.resolution() == ResolveLiquidationCommand.Resolution.INSURANCE) {
                for (long id : candidateIds) {
                    var route = accountBook.liquidationRoute(id);
                    if (route == null) continue;
                    var instrument = accountBook.instrument(route.instrumentId());
                    if (instrument == null
                            || identities.assetId(instrument.settleAsset()) != assetId) continue;
                    if (claimCount == claimIds.length) {
                        int capacity = Math.multiplyExact(claimCount, 2);
                        claimIds = java.util.Arrays.copyOf(claimIds, capacity);
                        claimLanes = java.util.Arrays.copyOf(claimLanes, capacity);
                        claimReceipts = java.util.Arrays.copyOf(claimReceipts, capacity);
                    }
                    int laneId = accountBook.topology().accountLaneId(route.userId());
                    claimIds[claimCount] = id;
                    claimLanes[claimCount] = laneId;
                    claimReceipts[claimCount++] = null;
                    readMask |= 1L << laneId;
                }
            }
            capturingClaims = true;
            accountBook.dispatchControlLanes(readMask, this);
        }

        @Override
        protected void applyLedger(SystemFunds ledger) {
            long nextDeficit = liquidation.deficitUnits();
            CoreLiquidationState.Status nextStatus;
            switch (command.resolution()) {
                case INSURANCE -> {
                    if (liquidation.status() != CoreLiquidationState.Status.INSURANCE_REQUIRED)
                        throw new CoreStateRejectedException(
                                "LIQUIDATION_STATE_CONFLICT",
                                "insurance resolution requires insurance state");
                    if (command.coveredUnits() > liquidation.deficitUnits())
                        throw new CoreStateRejectedException(
                                "INSURANCE_COVER_EXCEEDS_DEFICIT",
                                "insurance coverage must be within liquidation deficit");
                    long expectedCoverage =
                            InsuranceAllocationPolicy.resolve(
                                    claimReceipts,
                                    claimCount,
                                    liquidation.liquidationId(),
                                    assetId,
                                    ledger);
                    if (expectedCoverage < 0)
                        throw new CoreStateRejectedException(
                                "INSURANCE_RESOLUTION_ORDER_MISMATCH",
                                "insurance claims must resolve in deterministic priority order");
                    if (command.coveredUnits() != expectedCoverage)
                        throw new CoreStateRejectedException(
                                "INSURANCE_ALLOCATION_MISMATCH",
                                "insurance coverage does not match deterministic allocation");
                    if (command.coveredUnits() > ledger.insurance(assetId))
                        throw new CoreStateRejectedException(
                                "INSUFFICIENT_AVAILABLE_BALANCE",
                                "insurance fund balance is insufficient");
                    nextDeficit = Math.subtractExact(nextDeficit, command.coveredUnits());
                    nextStatus =
                            nextDeficit == 0
                                    ? CoreLiquidationState.Status.COMPLETED
                                    : CoreLiquidationState.Status.ADL_REQUIRED;
                    if (command.coveredUnits() != 0) {
                        ledger.setInsurance(
                                assetId,
                                Math.subtractExact(
                                        ledger.insurance(assetId), command.coveredUnits()),
                                Math.subtractExact(
                                        ledger.insuranceDeficit(assetId), command.coveredUnits()));
                    }
                }
                case ADL ->
                        throw new CoreStateRejectedException(
                                "INVALID_COMMAND",
                                "ADL resolution requires atomic target deleveraging");
                case COMPLETED -> {
                    if (command.coveredUnits() != 0)
                        throw new CoreStateRejectedException(
                                "INVALID_COMMAND", "completed resolution covers no units");
                    if (liquidation.deficitUnits() != 0)
                        throw new CoreStateRejectedException(
                                "LIQUIDATION_DEFICIT_REMAINS",
                                "liquidation deficit must be fully covered before completion");
                    nextStatus = CoreLiquidationState.Status.COMPLETED;
                }
                default -> throw new IllegalStateException("unknown liquidation resolution");
            }
            RiskScanner.LiquidationOrder current = liquidation;
            nextLiquidation =
                    new RiskScanner.LiquidationOrder(
                            current.liquidationId(),
                            current.userId(),
                            current.symbolId(),
                            current.marginMode(),
                            current.positionSide(),
                            current.instrument(),
                            current.triggerPriceSequence(),
                            current.signedQuantitySteps(),
                            current.closeQuantitySteps(),
                            nextDeficit,
                            current.executionPriceTicks(),
                            current.liquidationFeeRatePpm(),
                            current.liquidationFeeUnits(),
                            nextStatus,
                            0);
        }

        @Override
        public Object apply(int laneId) {
            if (capturingClaims) {
                if (accountBook.currentLaneOwns(sourceUserId)) {
                    liquidation = accountBook.liquidation(command.liquidationId());
                    if (liquidation == null)
                        throw new CoreStateRejectedException(
                                "LIQUIDATION_NOT_FOUND", "liquidation plan does not exist");
                }
                for (int index = 0; index < claimCount; index++) {
                    if (claimLanes[index] != laneId) continue;
                    var value = accountBook.liquidation(claimIds[index]);
                    if (value != null
                            && value.status() == CoreLiquidationState.Status.INSURANCE_REQUIRED)
                        claimReceipts[index] = value;
                }
                return null;
            }
            accountBook.replaceLiquidation(nextLiquidation);
            return null;
        }

        @Override
        public boolean getAsBoolean() {
            if (done) return true;
            if (capturingClaims) {
                if (!accountBook.pollControlLanes()) return false;
                capturingClaims = false;
            }
            if (!accountsDispatched) {
                accountBook.dispatchLedgerCommand(this);
                requireLedgerAccepted();
                accountBook.dispatchControlLanes(
                        accountBook.topology().accountLaneMask(sourceUserId), this);
                accountsDispatched = true;
            }
            if (!accountBook.pollControlLanes()) return false;
            finish();
            return true;
        }

        private void finish() {
            if (done) return;
            accountBook.setMetadata(
                    accountBook.productLine(), Math.incrementExact(accountBook.revision()));
            java.util.Arrays.fill(claimReceipts, 0, claimCount, null);
            liquidation = nextLiquidation = null;
            command = null;
            done = true;
        }
    }
}
