package com.surprising.aeron.service.trigger.command;

import com.surprising.aeron.exception.CoreStateRejectedException;
import com.surprising.aeron.model.InstrumentId;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.core.TradingCore;
import com.surprising.aeron.service.core.index.TriggerOrderIndex;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.risk.RiskScanner;
import com.surprising.aeron.support.collection.PrimitiveLongChangeSet;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.Accessors;

/**
 * 触发业务命令及续步入口：条件登记后由价格预算扫描选候选，OCO、追踪、过期和重试沿用原状态转换，再把子单交现有准入、撮合和结算。Owner 管页与交接，账户 Lane
 * 改触发和资金，必要的市场未平仓量由唯一账本读取。
 */
public final class TriggerOrderCommands {
    /** 直接控制槽使用的触发单变更种类，各项对应原触发状态转换。 */
    public enum Mutation {
        CANCEL,
        CLAIM,
        COMPLETE,
        TRAILING,
        EXPIRE,
        RETRY
    }

    private final TradingCore owner;

    @Accessors(fluent = true, chain = false)
    @Getter
    private final PrimitiveLongChangeSet closingTriggerIds = new PrimitiveLongChangeSet();

    private static final java.util.function.BooleanSupplier COMPLETE = () -> true;
    private final PendingTriggerScan reusableTriggerScan = new PendingTriggerScan();
    private final TriggerExecutionContinuation reusableTriggerExecution =
            new TriggerExecutionContinuation();

    public PrimitiveLongChangeSet collectClosingTriggerIds() {
        closingTriggerIds.clear();
        selectClosingTriggers(id -> {
            if (!owner.triggerOrderIndex().route(id).cancelRevisionAvailable())
                throw new ArithmeticException("trigger cancellation revision overflow");
            closingTriggerIds.add(id);
        });
        Math.addExact(owner.accountBook().revision(), closingTriggerIds.size());
        return closingTriggerIds;
    }

    public TriggerOrderCommands(TradingCore owner) {
        this.owner = java.util.Objects.requireNonNull(owner);
    }

    public void initializeTriggerScan(
            com.surprising.aeron.protocol.CoreProtocolModels.ApplyMarkPriceCommand command) {
        Integer symbolId = owner.identities().findSymbolId(command.instrumentId());
        RiskScanner.State scan = symbolId == null ? null : owner.accountBook().riskScan(symbolId);
        if (scan == null || scan.priceSequence() != command.priceSequence()) return;
        long upperId = owner.triggerOrderIndex().maxPendingId(command.instrumentId());
        owner.accountBook()
                .replaceRiskScan(
                        scan.withTriggerProgress(
                                        upperId == 0,
                                        TriggerOrderIndex.PHASE_GREATER_OR_EQUAL,
                                        Long.MAX_VALUE,
                                        Long.MAX_VALUE,
                                        upperId,
                                        command.markPriceTicks(),
                                        command.generatedAtEpochMillis())
                                .withTriggerOcoProgress(0, 0));
    }

    public java.util.function.BooleanSupplier pendingTriggerScan(String instrumentId, int maxWork) {
        Integer symbolId = owner.identities().findSymbolId(instrumentId);
        RiskScanner.State scan = symbolId == null ? null : owner.accountBook().riskScan(symbolId);
        if (scan == null || scan.triggerComplete()) return COMPLETE;
        return reusableTriggerScan.prepare(
                instrumentId, scan, Math.min(maxWork, owner.defaultTriggerScanBatchSize()));
    }

    private TriggerOrderIndex.TriggerRoute currentTriggerRoute(long id) {
        var receipt = owner.accountBook().changedTriggerOrder(id);
        return receipt == null
                ? owner.triggerOrderIndex().route(id)
                : TriggerOrderIndex.TriggerRoute.from(receipt);
    }

    @NoArgsConstructor(access = AccessLevel.PACKAGE)
    private final class PendingTriggerScan implements java.util.function.BooleanSupplier {
        private int instrumentId;
        private UUID commandId;
        private RiskScanner.State scan;
        private int remaining;
        private TriggerOrderIndex.TriggerCandidatePage page;
        private int candidate;
        private boolean ocoComplete, finished;
        private java.util.function.BooleanSupplier pending;
        private final ScanMutation reusableMutation = new ScanMutation();

        PendingTriggerScan prepare(String instrumentId, RiskScanner.State scan, int remaining) {
            this.instrumentId = com.surprising.product.api.utils.InstrumentIds.parse(instrumentId);
            this.scan = scan;
            this.remaining = remaining;
            long msb =
                    ((long) owner.productLine().ordinal() << 48)
                            ^ (instrumentId == null ? 0L : ((long) instrumentId.hashCode() << 16))
                            ^ 0x4d41524b50524943L;
            long lsb = scan.priceSequence();
            commandId = new UUID(msb, lsb);
            candidate = 0;
            page = null;
            pending = null;
            ocoComplete = false;
            finished = false;
            return this;
        }

        @Override
        public boolean getAsBoolean() {
            for (; ; ) {
                if (pending != null) {
                    if (!pending.getAsBoolean()) return false;
                    pending = null;
                }
                if (finished) return true;
                if (page == null) {
                    if (scan.triggerOcoOrderId() != 0) {
                        var trigger = currentTriggerRoute(scan.triggerOcoOrderId());
                        if (trigger != null
                                && trigger.status()
                                        == com.surprising.aeron.protocol.CoreProtocolModels
                                                .CoreTriggerOrderStatus.PENDING) {
                            cancelSiblings(
                                    trigger,
                                    scan.triggerOcoCursor() == 0
                                            ? Long.MAX_VALUE
                                            : scan.triggerOcoCursor(),
                                    true);
                            continue;
                        }
                        scan = scan.withTriggerOcoProgress(0, 0);
                        replaceRiskScan(scan);
                    }
                    if (remaining <= 0) return true;
                    int sourceIndex = scan.triggerPhase() / TriggerOrderIndex.PHASE_COMPLETE;
                    var source =
                            com.surprising.aeron.protocol.CoreProtocolModels.CoreTriggerPriceSource
                                    .values()[sourceIndex];
                    var mark = owner.accountBook().markPrice(scan.symbolId());
                    long sourcePrice =
                            source
                                            == com.surprising.aeron.protocol.CoreProtocolModels
                                                    .CoreTriggerPriceSource.MARK
                                    ? scan.triggerMarkPriceTicks()
                                    : mark == null || mark.priceSequence() != scan.priceSequence()
                                            ? 0
                                            : source
                                                            == com.surprising.aeron.protocol
                                                                    .CoreProtocolModels
                                                                    .CoreTriggerPriceSource.LAST
                                                    ? mark.lastPriceTicks()
                                                    : mark.indexPriceTicks();
                    page =
                            owner.triggerOrderIndex()
                                    .candidatesPage(
                                            instrumentId,
                                            source,
                                            sourcePrice,
                                            scan.triggerPhase() % TriggerOrderIndex.PHASE_COMPLETE,
                                            scan.triggerPriceCursor(),
                                            scan.triggerOrderCursor(),
                                            scan.triggerUpperId(),
                                            remaining);
                }
                if (candidate == page.ids().size()) {
                    int nextPhase =
                            page.complete()
                                    ? ((scan.triggerPhase() / TriggerOrderIndex.PHASE_COMPLETE) + 1)
                                            * TriggerOrderIndex.PHASE_COMPLETE
                                    : (scan.triggerPhase() / TriggerOrderIndex.PHASE_COMPLETE)
                                                    * TriggerOrderIndex.PHASE_COMPLETE
                                            + page.nextPhase();
                    replaceRiskScan(
                            scan.withTriggerProgress(
                                            nextPhase == 3 * TriggerOrderIndex.PHASE_COMPLETE,
                                            nextPhase,
                                            page.complete()
                                                    ? Long.MAX_VALUE
                                                    : page.nextPriceCursor(),
                                            page.complete()
                                                    ? Long.MAX_VALUE
                                                    : page.nextOrderCursor(),
                                            scan.triggerUpperId(),
                                            scan.triggerMarkPriceTicks(),
                                            scan.triggerGeneratedAtEpochMillis())
                                    .withTriggerOcoProgress(0, 0));
                    finished = true;
                    return true;
                }
                long id = page.idAt(candidate);
                var trigger = currentTriggerRoute(id);
                if (trigger == null
                        || trigger.status()
                                != com.surprising.aeron.protocol.CoreProtocolModels
                                        .CoreTriggerOrderStatus.PENDING) {
                    candidate++;
                    continue;
                }
                var source =
                        com.surprising.aeron.protocol.CoreProtocolModels.CoreTriggerPriceSource
                                .values()[scan.triggerPhase() / TriggerOrderIndex.PHASE_COMPLETE];
                var mark = owner.accountBook().markPrice(scan.symbolId());
                long price =
                        source
                                        == com.surprising.aeron.protocol.CoreProtocolModels
                                                .CoreTriggerPriceSource.MARK
                                ? scan.triggerMarkPriceTicks()
                                : source
                                                == com.surprising.aeron.protocol.CoreProtocolModels
                                                        .CoreTriggerPriceSource.LAST
                                        ? mark.lastPriceTicks()
                                        : mark.indexPriceTicks();
                long at = scan.triggerGeneratedAtEpochMillis();
                if (trigger.expiresAtEpochMillis() > 0
                        && at > 0
                        && trigger.expiresAtEpochMillis() <= at) {
                    candidate++;
                    mutateExpire(trigger.userId(), id, at);
                    continue;
                }
                if (trigger.triggerType()
                        == com.surprising.aeron.protocol.CoreProtocolModels.CoreTriggerOrderType
                                .TRAILING_STOP) {
                    boolean sell = trigger.side() == CoreOrderSide.SELL;
                    if (trigger.activationPriceTicks() > 0
                            && ((sell && price < trigger.activationPriceTicks())
                                    || (!sell && price > trigger.activationPriceTicks()))) {
                        candidate++;
                        continue;
                    }
                    long highest =
                            sell
                                    ? Math.max(trigger.highestPriceTicks(), price)
                                    : trigger.highestPriceTicks();
                    long lowest =
                            sell
                                    ? trigger.lowestPriceTicks()
                                    : trigger.lowestPriceTicks() == 0
                                            ? price
                                            : Math.min(trigger.lowestPriceTicks(), price);
                    long activated =
                            trigger.activatedAtEpochMillis() == 0
                                    ? at
                                    : trigger.activatedAtEpochMillis();
                    if (highest != trigger.highestPriceTicks()
                            || lowest != trigger.lowestPriceTicks()
                            || activated != trigger.activatedAtEpochMillis()) {
                        mutateTrailing(trigger.userId(), id, highest, lowest, activated);
                        continue;
                    }
                }
                if (!isTriggerConditionSatisfied(trigger, price)) {
                    candidate++;
                    continue;
                }
                if (!ocoComplete) {
                    if (remaining <= 0) {
                        replaceRiskScan(scan.withTriggerOcoProgress(id, Long.MAX_VALUE));
                        finished = true;
                        return true;
                    }
                    cancelSiblings(trigger, Long.MAX_VALUE, false);
                    continue;
                }
                ocoComplete = false;
                candidate++;
                pending =
                        beginTriggerExecution(
                                id, scan.priceSequence(), price, at, commandId, false);
            }
        }

        private void cancelSiblings(
                TriggerOrderIndex.TriggerRoute trigger, long cursor, boolean resumed) {
            var siblings = owner.triggerOrderIndex().ocoSiblingsDescending(trigger);
            int count = 0;
            long last = cursor;
            boolean more = false;
            for (var siblingIds = siblings.iterator(); siblingIds.hasNext(); ) {
                long id = siblingIds.nextLong();
                if (id == trigger.triggerOrderId() || id >= cursor) continue;
                if (count == remaining) {
                    more = true;
                    break;
                }
                count++;
                last = id;
            }
            boolean complete = !more;
            int work = count;
            long next = last;
            if (work == 0) {
                reusableMutation.completeSiblings(trigger, next, work, complete, resumed);
                return;
            }
            reusableMutation.prepareSiblings(
                    trigger, cursor, next, work, complete, resumed, siblings);
            submitMutation(trigger.userId());
        }

        private void mutateExpire(long userId, long triggerId, long at) {
            reusableMutation.prepareExpire(triggerId, at);
            submitMutation(userId);
        }

        private void mutateTrailing(
                long userId, long triggerId, long highest, long lowest, long activated) {
            reusableMutation.prepareTrailing(triggerId, highest, lowest, activated);
            submitMutation(userId);
        }

        private void submitMutation(long userId) {
            reusableMutation.userId = userId;
            pending = reusableMutation;
            owner.accountBook()
                    .dispatchControlLanes(
                            1L << owner.accountBook().topology().accountLaneId(userId),
                            reusableMutation);
        }

        /** 扫描页复用的账户任务：同一对象分别承担 Lane 操作和 Owner 完成轮询，使用前明确准备一种任务。 */
        private final class ScanMutation
                implements java.util.function.BooleanSupplier,
                        java.util.function.IntFunction<Object> {
            private static final byte EXPIRE = 1, TRAILING = 2, SIBLINGS = 3;
            private byte kind;
            private long userId, triggerId, arg1, arg2, arg3, cursor, next;
            private int work;
            private boolean complete, resumed;
            private TriggerOrderIndex.TriggerRoute trigger;
            private it.unimi.dsi.fastutil.longs.LongSortedSet siblings;

            void prepareExpire(long triggerId, long at) {
                clear();
                kind = EXPIRE;
                this.triggerId = triggerId;
                arg1 = at;
            }

            void prepareTrailing(long triggerId, long highest, long lowest, long activated) {
                clear();
                kind = TRAILING;
                this.triggerId = triggerId;
                arg1 = highest;
                arg2 = lowest;
                arg3 = activated;
            }

            void prepareSiblings(
                    TriggerOrderIndex.TriggerRoute trigger,
                    long cursor,
                    long next,
                    int work,
                    boolean complete,
                    boolean resumed,
                    it.unimi.dsi.fastutil.longs.LongSortedSet siblings) {
                clear();
                kind = SIBLINGS;
                this.trigger = trigger;
                this.cursor = cursor;
                this.next = next;
                this.work = work;
                this.complete = complete;
                this.resumed = resumed;
                this.siblings = siblings;
            }

            void completeSiblings(
                    TriggerOrderIndex.TriggerRoute trigger,
                    long next,
                    int work,
                    boolean complete,
                    boolean resumed) {
                this.trigger = trigger;
                this.next = next;
                this.work = work;
                this.complete = complete;
                this.resumed = resumed;
                finishSiblings();
            }

            private Object applyMutation() {
                return switch (kind) {
                    case EXPIRE ->
                            owner.accountBook().triggerOrders().expireTriggerOrder(triggerId, arg1);
                    case TRAILING ->
                            owner.accountBook()
                                    .triggerOrders()
                                    .updateTrailingTriggerOrder(triggerId, arg1, arg2, arg3);
                    case SIBLINGS -> {
                        boolean changed = false;
                        for (var siblingIds = siblings.iterator(); siblingIds.hasNext(); ) {
                            long id = siblingIds.nextLong();
                            if (id == trigger.triggerOrderId() || id >= cursor) continue;
                            if (id < next) break;
                            var sibling = owner.accountBook().triggerOrder(id);
                            if (sibling != null
                                    && sibling.status()
                                            == com.surprising.aeron.protocol.CoreProtocolModels
                                                    .CoreTriggerOrderStatus.PENDING)
                                changed |=
                                        owner.accountBook()
                                                .triggerOrders()
                                                .cancelTriggerOrder(trigger.userId(), id);
                        }
                        yield changed;
                    }
                    default -> throw new IllegalStateException("unknown trigger scan mutation");
                };
            }

            private void finishSiblings() {
                remaining -= work;
                if (!complete) {
                    scan = scan.withTriggerOcoProgress(trigger.triggerOrderId(), next);
                    replaceRiskScan(scan);
                    finished = true;
                } else if (resumed) {
                    scan = scan.withTriggerOcoProgress(0, 0);
                    replaceRiskScan(scan);
                } else ocoComplete = true;
            }

            void clear() {
                kind = 0;
                userId = triggerId = arg1 = arg2 = arg3 = cursor = next = 0;
                work = 0;
                complete = resumed = false;
                trigger = null;
                siblings = null;
            }

            @Override
            public Object apply(int ignoredLaneId) {
                return applyMutation();
            }

            @Override
            public boolean getAsBoolean() {
                if (!owner.accountBook().pollControlLanes()) return false;
                Object result =
                        owner.accountBook()
                                .controlLaneResult(
                                        owner.accountBook().topology().accountLaneId(userId));
                if (Boolean.TRUE.equals(result)) owner.requestCommitPublication();
                if (kind == SIBLINGS) finishSiblings();
                return true;
            }
        }
    }

    void replaceRiskScan(RiskScanner.State scan) {
        owner.accountBook().replaceRiskScan(scan);
        owner.requestCommitPublication();
    }

    static long trailingDelta(long base, long callbackRatePpm) {
        if (base <= 0 || callbackRatePpm <= 0) return 0;
        return Math.floorDiv(Math.multiplyExact(base, callbackRatePpm), 1_000_000L);
    }

    static boolean isTriggerConditionSatisfied(
            com.surprising.aeron.model.CoreTriggerOrderState trigger, long priceTicks) {
        if (trigger.triggerType()
                == com.surprising.aeron.protocol.CoreProtocolModels.CoreTriggerOrderType
                        .TRAILING_STOP) {
            boolean sell =
                    trigger.side()
                            == com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderSide.SELL;
            long base = sell ? trigger.highestPriceTicks() : trigger.lowestPriceTicks();
            if (base <= 0 || trigger.activatedAtEpochMillis() <= 0) return false;
            long delta = trailingDelta(base, trigger.callbackRatePpm());
            long threshold = sell ? Math.subtractExact(base, delta) : Math.addExact(base, delta);
            return sell ? priceTicks <= threshold : priceTicks >= threshold;
        }
        return trigger.triggerCondition()
                        == com.surprising.aeron.protocol.CoreProtocolModels.CoreTriggerCondition
                                .GREATER_OR_EQUAL
                ? priceTicks >= trigger.triggerPriceTicks()
                : priceTicks <= trigger.triggerPriceTicks();
    }

    static boolean isTriggerConditionSatisfied(
            TriggerOrderIndex.TriggerRoute trigger, long priceTicks) {
        if (trigger.triggerType()
                == com.surprising.aeron.protocol.CoreProtocolModels.CoreTriggerOrderType
                        .TRAILING_STOP) {
            boolean sell =
                    trigger.side()
                            == com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderSide.SELL;
            long base = sell ? trigger.highestPriceTicks() : trigger.lowestPriceTicks();
            if (base <= 0 || trigger.activatedAtEpochMillis() <= 0) return false;
            long delta = trailingDelta(base, trigger.callbackRatePpm());
            long threshold = sell ? Math.subtractExact(base, delta) : Math.addExact(base, delta);
            return sell ? priceTicks <= threshold : priceTicks >= threshold;
        }
        return trigger.triggerCondition()
                        == com.surprising.aeron.protocol.CoreProtocolModels.CoreTriggerCondition
                                .GREATER_OR_EQUAL
                ? priceTicks >= trigger.triggerPriceTicks()
                : priceTicks <= trigger.triggerPriceTicks();
    }

    private com.surprising.aeron.model.CoreTriggerOrderState executableTrigger(
            com.surprising.aeron.model.CoreTriggerOrderState trigger,
            long sequence,
            long price,
            Integer symbolId) {
        if (trigger == null)
            throw new CoreStateRejectedException(
                    "TRIGGER_ORDER_NOT_FOUND", "trigger order not found");
        if (trigger.status()
                != com.surprising.aeron.protocol.CoreProtocolModels.CoreTriggerOrderStatus.PENDING)
            return null;
        var mark = symbolId == null ? null : owner.accountBook().markPrice(symbolId);
        long selectedPrice =
                mark == null
                        ? 0
                        : switch (trigger.priceSource()) {
                            case MARK -> mark.markPriceTicks();
                            case LAST -> mark.lastPriceTicks();
                            case INDEX -> mark.indexPriceTicks();
                        };
        if (mark == null
                || selectedPrice <= 0
                || mark.priceSequence() != sequence
                || selectedPrice != price
                || !isTriggerConditionSatisfied(trigger, price))
            throw new CoreStateRejectedException(
                    "TRIGGER_CONDITION_NOT_MET", "trigger price is not executable");
        return trigger;
    }

    private PlaceOrderCommand childOrder(
            com.surprising.aeron.model.CoreTriggerOrderState trigger,
            long price,
            com.surprising.aeron.service.instrument.CoreInstrument instrument,
            long orderId) {
        long limit =
                trigger.orderType()
                                == com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderType
                                        .LIMIT
                        ? (trigger.priceTicks() > 0 ? trigger.priceTicks() : price)
                        : 0;
        return new PlaceOrderCommand(
                orderId,
                trigger.instrumentId(),
                trigger.side(),
                limit,
                trigger.quantitySteps(),
                instrument.contractType()
                        != com.surprising.instrument.api.model.InstrumentApiModels.ContractType
                                .SPOT,
                trigger.marginMode(),
                trigger.positionSide(),
                trigger.orderType(),
                trigger.timeInForce(),
                false,
                "TRIGGER:" + trigger.triggerOrderId());
    }

    public static void validateOcoPair(
            CoreTriggerOrderStateView first, CoreTriggerOrderStateView second) {
        if (first == null
                || second == null
                || first.ocoGroupId().isBlank()
                || !first.ocoGroupId().equals(second.ocoGroupId())
                || first.userId() != second.userId()
                || first.productLine() != second.productLine()
                || !first.instrumentId().equals(second.instrumentId())
                || first.side() != second.side()
                || first.marginMode() != second.marginMode()
                || first.positionSide() != second.positionSide()
                || first.quantitySteps() != second.quantitySteps()
                || first.triggerOrderId() == second.triggerOrderId()
                || first.clientTriggerOrderId().equals(second.clientTriggerOrderId())
                || first.triggerType() != CoreTriggerOrderType.TAKE_PROFIT
                || second.triggerType() != CoreTriggerOrderType.STOP_LOSS
                || (first.side()
                                == com.surprising.aeron.protocol.CoreProtocolModels.CoreOrderSide
                                        .SELL
                        ? first.triggerPriceTicks() <= second.triggerPriceTicks()
                        : first.triggerPriceTicks() >= second.triggerPriceTicks())) {
            throw new CoreStateRejectedException(
                    "INVALID_COMMAND", "invalid take-profit / stop-loss OCO pair");
        }
    }

    long preparedTriggerPositionKey(
            long userId, com.surprising.aeron.protocol.CoreTriggerOrderStateView trigger) {
        if (!owner.productLine().isDerivative()) return 0;
        return owner.identities()
                .positionKey(
                        userId,
                        InstrumentId.requireValid(trigger.instrumentId()),
                        trigger.positionSide());
    }

    private long triggerChildOrderId(long triggerOrderId) {
        long candidate = ((triggerOrderId << 1) | 1L) & Long.MAX_VALUE;
        long first = candidate;
        while (owner.orderIdInUse(candidate)) {
            candidate = candidate == Long.MAX_VALUE ? 1 : candidate + 2;
            if (candidate == first)
                throw new CoreStateRejectedException(
                        "INVALID_COMMAND", "trigger child order IDs exhausted");
        }
        return candidate;
    }

    public void executeUpsertAlgoOrder(CoreMessage message, long clusterTimestamp) {
        var algo =
                com.surprising.aeron.protocol.CoreAlgoOrderCodec.decodeCommand(
                        message.payloadUnsafe());
        var current = owner.accountBook().algoRoute(algo.algoOrderId());
        long userId = message.header().userId();
        if (current != null && current.userId() != userId)
            throw new CoreStateRejectedException(
                    "ALGO_ORDER_OWNER_MISMATCH", "algo order belongs to another user");
        int symbolId = -1;
        if (algo instanceof com.surprising.aeron.protocol.CoreAlgoOrderCommand.Create create) {
            symbolId = owner.identities().symbolId(create.instrumentId());
        } else if (current != null) symbolId = owner.identities().symbolId(current.instrumentId());
        owner.directCommand.deferAlgoUpsertControl(userId, algo, symbolId, clusterTimestamp);
    }

    public void executeUpdateCancelAllAfter(CoreMessage message) {
        owner.accountBook()
                .updateCancelAllAfter(
                        message.header().userId(),
                        com.surprising.aeron.protocol.CoreCancelAllAfterCodec.decodeCommand(
                                message.payloadUnsafe()));
        owner.requestCommitPublication();
    }

    public void executePlaceTriggerOcoPair(CoreMessage message, long clusterTimestamp) {
        var views =
                com.surprising.aeron.protocol.CoreTriggerOrderCodec.decodePlacementList(
                        message.payloadUnsafe());
        if (views.size() != 2)
            throw new CoreStateRejectedException("INVALID_COMMAND", "OCO requires two legs");
        var first =
                views.get(0)
                        .materialize(
                                message.header().productLine(),
                                message.header().userId(),
                                clusterTimestamp);
        var second =
                views.get(1)
                        .materialize(
                                message.header().productLine(),
                                message.header().userId(),
                                clusterTimestamp);
        validateOcoPair(first, second);
        var instrument = owner.accountBook().instrument(first.instrumentId());
        if (instrument != null) {
            instrument.requireOrderEnabled(first.orderType(), first.timeInForce(), false, false);
            instrument.requireOrderEnabled(second.orderType(), second.timeInForce(), false, false);
        }
        int symbolId = owner.identities().symbolId(first.instrumentId());
        long positionKey = preparedTriggerPositionKey(message.header().userId(), first);
        boolean settled = owner.accountBook().systemFunds().lifecycleSettlement(symbolId) != 0;
        owner.directCommand.deferTriggerOcoPairControl(
                message.header().userId(), first, second, symbolId, positionKey, settled);
    }

    public void executePlaceTriggerOrder(CoreMessage message, long clusterTimestamp) {
        var trigger =
                com.surprising.aeron.protocol.CoreTriggerOrderCodec.decodePlacement(
                                message.payloadUnsafe())
                        .materialize(
                                message.header().productLine(),
                                message.header().userId(),
                                clusterTimestamp);
        var maintenanceInstrument = owner.accountBook().instrument(trigger.instrumentId());
        if (maintenanceInstrument != null) {
            maintenanceInstrument.requireOrderEnabled(
                    trigger.orderType(), trigger.timeInForce(), false, false);
        }
        int symbolId = owner.identities().symbolId(trigger.instrumentId());
        long positionKey = preparedTriggerPositionKey(message.header().userId(), trigger);
        boolean instrumentSettled =
                owner.accountBook().systemFunds().lifecycleSettlement(symbolId) != 0;
        owner.directCommand.deferTriggerUpsertControl(
                message.header().userId(), trigger, symbolId, positionKey, instrumentSettled);
    }

    public void executeCancelTriggerOrder(CoreMessage message) {
        long triggerOrderId =
                com.surprising.aeron.protocol.CoreTriggerOrderCodec.decodeId(
                        message.payloadUnsafe());
        owner.directCommand.deferTriggerMutationControl(
                message.header().userId(), Mutation.CANCEL, triggerOrderId, 0, 0, 0, false, null);
    }

    public void executeClaimTriggerOrder(CoreMessage message) {
        long[] claim =
                com.surprising.aeron.protocol.CoreTriggerOrderCodec.decodeClaim(
                        message.payloadUnsafe());
        owner.directCommand.deferTriggerMutationControl(
                requireTriggerOwner(claim[0]),
                Mutation.CLAIM,
                claim[0],
                claim[1],
                claim[2],
                claim[3],
                false,
                null);
    }

    public void executeCompleteTriggerOrder(CoreMessage message) {
        long[] complete =
                com.surprising.aeron.protocol.CoreTriggerOrderCodec.decodeComplete(
                        message.payloadUnsafe());
        owner.directCommand.deferTriggerMutationControl(
                requireTriggerOwner(complete[0]),
                Mutation.COMPLETE,
                complete[0],
                complete[2],
                complete[3],
                0,
                complete[1] == 1,
                "");
    }

    public void executeUpdateTriggerTrailing(CoreMessage message) {
        long[] trailing =
                com.surprising.aeron.protocol.CoreTriggerOrderCodec.decodeTrailing(
                        message.payloadUnsafe());
        owner.directCommand.deferTriggerMutationControl(
                requireTriggerOwner(trailing[0]),
                Mutation.TRAILING,
                trailing[0],
                trailing[1],
                trailing[2],
                trailing[3],
                false,
                null);
    }

    public void executeExpireTriggerOrder(CoreMessage message) {
        long[] lifecycle =
                com.surprising.aeron.protocol.CoreTriggerOrderCodec.decodeLifecycle(
                        message.payloadUnsafe());
        owner.directCommand.deferTriggerMutationControl(
                requireTriggerOwner(lifecycle[0]),
                Mutation.EXPIRE,
                lifecycle[0],
                lifecycle[1],
                0,
                0,
                false,
                null);
    }

    public void executeRetryTriggerOrder(CoreMessage message) {
        long[] lifecycle =
                com.surprising.aeron.protocol.CoreTriggerOrderCodec.decodeLifecycle(
                        message.payloadUnsafe());
        owner.directCommand.deferTriggerMutationControl(
                requireTriggerOwner(lifecycle[0]),
                Mutation.RETRY,
                lifecycle[0],
                lifecycle[1],
                message.header().submittedAtEpochMillis(),
                0,
                false,
                null);
    }

    public void executeTriggerOrder(CoreMessage message) {
        long[] execute =
                com.surprising.aeron.protocol.CoreTriggerOrderCodec.decodeExecute(
                        message.payloadUnsafe());
        long triggerId = execute[0],
                triggerSequence = execute[1],
                price = execute[2],
                triggeredAt = execute[3];
        owner.directCommand.deferControl(
                beginTriggerExecution(
                        triggerId,
                        triggerSequence,
                        price,
                        triggeredAt,
                        message.header().commandId(),
                        true));
    }

    private java.util.function.BooleanSupplier beginTriggerExecution(
            long triggerId,
            long triggerSequence,
            long price,
            long triggeredAt,
            UUID commandId,
            boolean cancelOco) {
        var route = owner.triggerOrderIndex().route(triggerId);
        if (route == null)
            throw new CoreStateRejectedException(
                    "TRIGGER_ORDER_NOT_FOUND", "trigger order not found");
        if (route.status()
                != com.surprising.aeron.protocol.CoreProtocolModels.CoreTriggerOrderStatus.PENDING)
            return COMPLETE;
        long childOrderId = triggerChildOrderId(triggerId);
        return reusableTriggerExecution.prepare(
                route,
                triggerId,
                triggerSequence,
                price,
                triggeredAt,
                commandId,
                cancelOco,
                childOrderId);
    }

    /** 触发子单准入的复用续步：必要时先查询唯一账本，再派发所属账户 Lane 完成触发认领和冻结，Owner 收集回执后交撮合。 */
    private final class TriggerExecutionContinuation
            implements java.util.function.BooleanSupplier, java.util.function.IntFunction<Object> {
        private com.surprising.aeron.model.CoreTriggerOrderState trigger;
        private long triggerId, triggerSequence, price, triggeredAt, childSequence, childOrderId;
        private UUID commandId;
        private int laneId;
        private int baseAssetId, quoteAssetId, settleAssetId;
        private com.surprising.aeron.service.order.OrderCheckService.Context decision;
        private long openInterest;
        private boolean accountDispatched;
        private it.unimi.dsi.fastutil.longs.LongSortedSet siblings;

        java.util.function.BooleanSupplier prepare(
                TriggerOrderIndex.TriggerRoute route,
                long triggerId,
                long triggerSequence,
                long price,
                long triggeredAt,
                UUID commandId,
                boolean cancelOco,
                long childOrderId) {
            this.childOrderId = childOrderId;
            trigger = null;
            this.triggerId = triggerId;
            this.triggerSequence = triggerSequence;
            this.price = price;
            this.triggeredAt = triggeredAt;
            this.commandId = commandId;
            decision =
                    com.surprising.aeron.service.order.OrderCheckService.context(
                            owner.accountBook(),
                            owner.identities(),
                            route.instrumentId(),
                            owner.currentClusterTimestamp());
            baseAssetId = owner.identities().assetId(decision.instrument().baseAsset());
            quoteAssetId = owner.identities().assetId(decision.instrument().quoteAsset());
            settleAssetId = owner.identities().assetId(decision.instrument().settleAsset());
            if (decision.instrument().usesOpenInterestForUserLimit()) {
                openInterest =
                        owner.accountBook()
                                .ledgerOrderCheckOpenInterest(decision.instrument().instrumentId());
            } else openInterest = 0;
            accountDispatched = false;
            childSequence =
                    Math.addExact(
                            Math.addExact(owner.appliedCommandCount(), 2),
                            owner.queuedMatchingCount());
            siblings =
                    cancelOco
                            ? owner.triggerOrderIndex().ocoSiblingsDescending(route)
                            : it.unimi.dsi.fastutil.longs.LongSortedSets.EMPTY_SET;
            laneId = owner.accountBook().topology().accountLaneId(route.userId());
            return this;
        }

        @Override
        public Object apply(int ignoredLaneId) {
            trigger =
                    executableTrigger(
                            owner.accountBook().triggerOrder(triggerId),
                            triggerSequence,
                            price,
                            decision.symbolId());
            if (trigger == null) return null;
            com.surprising.aeron.service.order.ResolvedPlaceOrder order = null;
            String failureReason = "";
            try {
                order =
                        com.surprising.aeron.service.order.OrderCheckService.resolve(
                                decision,
                                trigger.userId(),
                                childOrder(trigger, price, trigger.instrument(), childOrderId));
            } catch (CoreStateRejectedException rejected) {
                failureReason = rejected.code();
            }
            int assetId =
                    order == null
                            ? 0
                            : order.reservationAsset().equals(decision.instrument().baseAsset())
                                    ? baseAssetId
                                    : order.reservationAsset()
                                                    .equals(decision.instrument().quoteAsset())
                                            ? quoteAssetId
                                            : settleAssetId;
            for (var siblingIds = siblings.iterator(); siblingIds.hasNext(); ) {
                long siblingId = siblingIds.nextLong();
                if (siblingId == triggerId) continue;
                var sibling = owner.accountBook().triggerOrder(siblingId);
                if (sibling != null
                        && sibling.status()
                                == com.surprising.aeron.protocol.CoreProtocolModels
                                        .CoreTriggerOrderStatus.PENDING)
                    owner.accountBook()
                            .triggerOrders()
                            .cancelTriggerOrder(trigger.userId(), siblingId);
            }
            owner.accountBook()
                    .triggerOrders()
                    .claimTriggerOrder(triggerId, triggerSequence, price, triggeredAt);
            trigger = owner.accountBook().triggerOrder(triggerId);
            if (!failureReason.isEmpty()) {
                owner.accountBook()
                        .triggerOrders()
                        .completeTriggerOrder(triggerId, false, 0, failureReason, triggeredAt);
                return null;
            }
            var key =
                    owner.identities()
                            .prepareClientKeyInCurrentLane(trigger.userId(), order.clientOrderId());
            try {
                var receipt =
                        owner.accountBook()
                                .placeTriggerChildInLane(
                                        trigger.userId(),
                                        order,
                                        commandId,
                                        childSequence,
                                        openInterest,
                                        owner.identities(),
                                        com.surprising.aeron.service.core.identity.IdIndex
                                                .clientKeyValue(key),
                                        assetId,
                                        decision.lifecycleSettled(),
                                        decision.fundingInProgress());
                return receipt;
            } catch (CoreStateRejectedException rejected) {
                if (key != 0)
                    owner.identities()
                            .rollbackClientKeyInCurrentLane(
                                    trigger.userId(), order.clientOrderId(), key);
                owner.accountBook()
                        .triggerOrders()
                        .completeTriggerOrder(triggerId, false, 0, rejected.code(), triggeredAt);
                return null;
            } catch (RuntimeException | Error failure) {
                if (key != 0)
                    owner.identities()
                            .rollbackClientKeyInCurrentLane(
                                    trigger.userId(), order.clientOrderId(), key);
                throw failure;
            }
        }

        @Override
        public boolean getAsBoolean() {
            if (!accountDispatched) {
                owner.accountBook().dispatchControlLanes(1L << laneId, this);
                accountDispatched = true;
            }
            if (!owner.accountBook().pollControlLanes()) return false;
            var result = owner.accountBook().controlLaneResult(laneId);
            owner.requestCommitPublication();
            if (result != null) {
                var receipt = (com.surprising.aeron.service.order.Order) result;
                owner.accountBook()
                        .pendingReservations()
                        .collectControlReservation(receipt, childSequence);
                owner.resultBuilder.markUserChanged(trigger.userId());
                owner.resultBuilder.markOrderChanged(receipt.orderId());
                owner.queueTriggerMatching(
                        trigger, triggerSequence, price, triggeredAt, commandId, receipt);
            }
            trigger = null;
            decision = null;
            commandId = null;
            siblings = null;
            return true;
        }
    }

    private void selectClosingTriggers(java.util.function.LongConsumer selected) {
        owner.seedChangeAccumulators();
        if (!owner.accountBook().hasChangedPositions()) return;
        org.eclipse.collections.api.iterator.LongIterator changedPositions =
                owner.accountBook().changedPositionIterator();
        while (changedPositions.hasNext()) {
            long positionKey = changedPositions.next();
            var previous = owner.accountBook().currentPatchPositionBefore(positionKey);
            if (previous == null || previous.signedQuantitySteps() == 0) continue;
            var current = owner.accountBook().changedPositionValue(positionKey);
            if (current != null && current.signedQuantitySteps() != 0) continue;
            int instrumentId = previous.instrument().instrumentIdValue();
            var previousMarginMode = previous.marginMode();
            for (var triggerIds = owner.triggerOrderIndex().ids(previous.userId()).iterator();
                    triggerIds.hasNext(); ) {
                long triggerOrderId = triggerIds.nextLong();
                var trigger = currentTriggerRoute(triggerOrderId);
                if (trigger == null
                        || trigger.status()
                                != com.surprising.aeron.protocol.CoreProtocolModels
                                        .CoreTriggerOrderStatus.PENDING) continue;
                if (instrumentId != trigger.instrumentId()
                        || trigger.positionSide() != previous.positionSide()
                        || trigger.marginMode() != previousMarginMode) continue;
                selected.accept(triggerOrderId);
            }
        }
    }

    long requireTriggerOwner(long triggerOrderId) {
        var trigger = currentTriggerRoute(triggerOrderId);
        if (trigger == null) {
            throw new CoreStateRejectedException(
                    "TRIGGER_ORDER_NOT_FOUND", "trigger order does not exist");
        }
        return trigger.userId();
    }
}
