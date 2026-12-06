package com.surprising.aeron.service.order;

import com.surprising.aeron.exception.CoreStateRejectedException;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.account.AccountCommandService;
import com.surprising.aeron.service.adl.AdlService;
import com.surprising.aeron.service.core.TradingCore;
import com.surprising.aeron.service.funding.FundingSettlementService;
import com.surprising.aeron.service.liquidation.LiquidationService;
import com.surprising.aeron.service.risk.RiskScanner;
import com.surprising.aeron.service.trigger.command.TriggerOrderCommands;
import java.util.Objects;
import java.util.function.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import lombok.experimental.Accessors;

@Accessors(fluent = true, chain = false)
public final class DirectOrderCommand {
    private final TradingCore owner;

    @Getter(value = AccessLevel.PACKAGE)
    private CoreMessage command;

    private CommandFingerprint fingerprint;
    private TradingCore.SourceKey sourceKey;

    @Getter(value = AccessLevel.PACKAGE)
    private long commitFenceTimestamp;

    private long commitFenceClusterPosition;
    @Getter private boolean active;
    private long beforeRevision;

    @Getter(value = AccessLevel.PACKAGE)
    private long checkpoint;

    private long identityCheckpoint;
    private BooleanSupplier controlWork;

    @Getter(value = AccessLevel.PACKAGE)
    private ResponseStatus status;

    @Getter(value = AccessLevel.PACKAGE)
    private CoreResultCode resultCode;

    @Getter @Setter
    private com.surprising.aeron.service.core.change.AccountPartitionCommit commitEvent;

    @Getter private boolean finalizationPrepared;
    private final FundingControlContinuation fundingControl = new FundingControlContinuation();
    private final RiskScanControlContinuation riskScanControl = new RiskScanControlContinuation();
    private final AdlControlContinuation adlControl = new AdlControlContinuation();
    private final LiquidationResolutionControlContinuation liquidationResolutionControl =
            new LiquidationResolutionControlContinuation();
    private final AccountCommandService accountControl = new AccountCommandService();
    private final BooleanSupplier accountControlWork;
    private final TriggerControlContinuation triggerControl = new TriggerControlContinuation();
    private static final BooleanSupplier COMPLETE_CONTROL = () -> true;
    @Getter private FundingSettlementService.FundingWork reusableFundingWork;
    @Getter private AdlService.AdlWork reusableAdlWork;
    private LiquidationService.ResolutionWork reusableResolutionWork;
    private RiskScanner reusableRiskCoordinator;

    public DirectOrderCommand(TradingCore owner) {
        this.owner = Objects.requireNonNull(owner);
        accountControlWork =
                () -> {
                    if (!accountControl.getAsBoolean()) return false;
                    if (accountControl.stateChanged()) this.owner.requestCommitPublication();
                    return true;
                };
    }

    public void initialize(
            CoreMessage command,
            CommandFingerprint fingerprint,
            TradingCore.SourceKey sourceKey,
            long timestamp,
            long position,
            long beforeRevision,
            long checkpoint,
            long identityCheckpoint) {
        CoreGuards.rejectStateIf(active, "direct command slot is occupied");
        this.command = Objects.requireNonNull(command);
        this.fingerprint = Objects.requireNonNull(fingerprint);
        this.sourceKey = Objects.requireNonNull(sourceKey);
        this.beforeRevision = beforeRevision;
        this.checkpoint = checkpoint;
        this.identityCheckpoint = identityCheckpoint;
        commitFenceTimestamp = timestamp;
        commitFenceClusterPosition = position;
        active = true;
    }

    public boolean hasControlWork() {
        return controlWork != null;
    }

    public void result(ResponseStatus status, CoreResultCode resultCode) {
        this.status = status;
        this.resultCode = resultCode;
    }

    public void markFinalizationPrepared() {
        finalizationPrepared = true;
    }

    public void clearFinalizationPrepared() {
        finalizationPrepared = false;
    }

    public void clearCommitEvent() {
        commitEvent = null;
    }

    public void deferControl(BooleanSupplier work) {
        CoreGuards.rejectStateIf(controlWork != null, "command already has pending work");
        controlWork = Objects.requireNonNull(work);
    }

    public void deferFundingControl(FundingSettlementService.FundingWork work) {
        CoreGuards.rejectStateIf(controlWork != null, "command already has pending work");
        reusableFundingWork = Objects.requireNonNull(work);
        controlWork = fundingControl;
    }

    public void deferRiskScanControl(
            RiskScanner risk,
            int symbolId,
            String instrumentId,
            int maxUsers,
            int pendingBefore,
            long startedAt,
            long beforeRevision) {
        CoreGuards.rejectStateIf(controlWork != null, "command already has pending work");
        riskScanControl.prepare(
                risk, symbolId, instrumentId, maxUsers, pendingBefore, startedAt, beforeRevision);
        controlWork = riskScanControl;
    }

    public void deferAdlControl(AdlService.AdlWork work) {
        CoreGuards.rejectStateIf(controlWork != null, "command already has pending work");
        reusableAdlWork = Objects.requireNonNull(work);
        controlWork = adlControl;
    }

    public void deferLiquidationResolutionControl(LiquidationService.ResolutionWork work) {
        CoreGuards.rejectStateIf(controlWork != null, "command already has pending work");
        reusableResolutionWork = Objects.requireNonNull(work);
        controlWork = liquidationResolutionControl;
    }

    public LiquidationService.ResolutionWork reusableLiquidationResolutionWork() {
        return reusableResolutionWork;
    }

    public RiskScanner reusableRiskScanCoordinator(int maxUsers) {
        if (reusableRiskCoordinator == null) {
            reusableRiskCoordinator =
                    new RiskScanner(
                            maxUsers,
                            owner.positionUserIndex(),
                            owner.accountBook(),
                            owner.identities());
        } else reusableRiskCoordinator.resetForCommand(maxUsers);
        return reusableRiskCoordinator;
    }

    public void deferBalanceAdjustment(long userId, String asset, long deltaUnits) {
        CoreGuards.rejectStateIf(controlWork != null, "command already has pending work");
        accountControl.prepareBalanceAdjustment(
                owner.accountBook(), owner.identities(), userId, asset, deltaUnits);
        controlWork = accountControlWork;
    }

    public void deferTransferOut(long userId, TransferFundsCommand command) {
        CoreGuards.rejectStateIf(controlWork != null, "command already has pending work");
        accountControl.prepareTransferOut(owner.accountBook(), owner.identities(), userId, command);
        controlWork = accountControlWork;
    }

    public void deferTransferComplete(long userId, long transferId) {
        CoreGuards.rejectStateIf(controlWork != null, "command already has pending work");
        accountControl.prepareTransferCompletion(owner.accountBook(), userId, transferId);
        controlWork = accountControlWork;
    }

    public void deferLeverageChange(long userId, UpdateLeverageCommand command) {
        CoreGuards.rejectStateIf(controlWork != null, "command already has pending work");
        accountControl.prepareLeverageChange(
                owner.accountBook(), owner.identities(), userId, command);
        controlWork = accountControlWork;
    }

    public void deferPositionModeChange(long userId, UpdatePositionModeCommand command) {
        CoreGuards.rejectStateIf(controlWork != null, "command already has pending work");
        accountControl.preparePositionModeChange(owner.accountBook(), userId, command);
        controlWork = accountControlWork;
    }

    public void deferPositionMarginAdjustment(long userId, AdjustPositionMarginCommand command) {
        CoreGuards.rejectStateIf(controlWork != null, "command already has pending work");
        accountControl.preparePositionMarginAdjustment(
                owner.accountBook(), owner.identities(), userId, command);
        controlWork = accountControlWork;
    }

    public void deferTriggerMutationControl(
            long userId,
            TriggerOrderCommands.Mutation mutation,
            long triggerOrderId,
            long arg1,
            long arg2,
            long arg3,
            boolean flag,
            String text) {
        CoreGuards.rejectStateIf(controlWork != null, "command already has pending work");
        triggerControl.prepareMutation(
                userId, mutation, triggerOrderId, arg1, arg2, arg3, flag, text);
        owner.accountBook()
                .dispatchControlLanes(
                        1L << owner.accountBook().topology().accountLaneId(userId), triggerControl);
        controlWork = triggerControl;
    }

    public void deferTriggerUpsertControl(
            long userId,
            CoreTriggerOrderStateView trigger,
            int symbolId,
            long positionKey,
            boolean instrumentSettled) {
        CoreGuards.rejectStateIf(controlWork != null, "command already has pending work");
        triggerControl.prepareTriggerUpsert(
                userId, trigger, symbolId, positionKey, instrumentSettled);
        owner.accountBook()
                .dispatchControlLanes(
                        1L << owner.accountBook().topology().accountLaneId(userId), triggerControl);
        controlWork = triggerControl;
    }

    public void deferTriggerOcoPairControl(
            long userId,
            CoreTriggerOrderStateView first,
            CoreTriggerOrderStateView second,
            int symbolId,
            long positionKey,
            boolean instrumentSettled) {
        CoreGuards.rejectStateIf(controlWork != null, "command already has pending work");
        triggerControl.prepareTriggerUpsert(
                userId, first, symbolId, positionKey, instrumentSettled);
        triggerControl.secondTrigger = second;
        owner.accountBook()
                .dispatchControlLanes(
                        1L << owner.accountBook().topology().accountLaneId(userId), triggerControl);
        controlWork = triggerControl;
    }

    public void deferAlgoUpsertControl(
            long userId, CoreAlgoOrderCommand algo, int symbolId, long clusterTimestamp) {
        CoreGuards.rejectStateIf(controlWork != null, "command already has pending work");
        triggerControl.prepareAlgoUpsert(userId, algo, symbolId, clusterTimestamp);
        owner.accountBook()
                .dispatchControlLanes(
                        1L << owner.accountBook().topology().accountLaneId(userId), triggerControl);
        controlWork = triggerControl;
    }

    public CoreResponse poll() {
        owner.assertOwner();
        CoreGuards.rejectStateIf(!active, "no pending direct command");
        if (status == null) {
            try {
                if (!controlWork.getAsBoolean()) return null;
                status = ResponseStatus.APPLIED;
                resultCode = CoreResultCode.NONE;
            } catch (CoreStateRejectedException failure) {
                status = ResponseStatus.REJECTED;
                resultCode = CoreResultCode.fromRejectionCode(failure.code());
            } catch (ArithmeticException failure) {
                status = ResponseStatus.REJECTED;
                resultCode = CoreResultCode.ARITHMETIC_OVERFLOW;
            } catch (IllegalArgumentException failure) {
                status = ResponseStatus.REJECTED;
                resultCode = CoreResultCode.INVALID_COMMAND;
            }
            controlWork = null;
        }
        if (status != ResponseStatus.APPLIED
                && (owner.commits.publication.dirty()
                        || owner.accountBook().revision() != beforeRevision
                        || owner.accountBook().hasUncommittedCommandChanges())) {
            if (controlWork == null) {
                owner.commits.publication.clearBatchState();
                controlWork =
                        owner.accountBook()
                                .beginCommandRollback(
                                        checkpoint,
                                        Math.incrementExact(owner.appliedCommandCount()));
            }
            if (!controlWork.getAsBoolean()) return null;
            owner.identities().rollbackPositionKeys(identityCheckpoint);
            controlWork = null;
        }
        return owner.finishDirectCommand(
                command,
                commitFenceTimestamp,
                commitFenceClusterPosition,
                sourceKey,
                fingerprint,
                beforeRevision,
                checkpoint,
                identityCheckpoint,
                status,
                resultCode);
    }

    public void clear() {
        riskScanControl.clear();
        accountControl.clear();
        triggerControl.clear();
        active = false;
        command = null;
        fingerprint = null;
        sourceKey = null;
        beforeRevision = checkpoint = identityCheckpoint = 0;
        controlWork = null;
        status = null;
        resultCode = null;
        commitEvent = null;
        finalizationPrepared = false;
        commitFenceTimestamp = commitFenceClusterPosition = 0;
    }

    /** 资金费工作完成后的 Owner 收集步骤，整理进度和受影响用户。 */
    private final class FundingControlContinuation implements BooleanSupplier {
        @Override
        public boolean getAsBoolean() {
            var work = reusableFundingWork;
            if (!work.poll()) return false;
            var result = work.result();
            owner.requestCommitPublication();
            owner.resultBuilder.commandFundingProgress = result.progress();
            owner.resultBuilder.addChangedUsersFromFundingPayments(result.payments());
            owner.notifyReplayFundingObserver(result);
            return true;
        }
    }

    /** 在同一条风险命令内衔接风险扫描和剩余预算内的触发扫描，不建立新业务队列。 */
    private final class RiskScanControlContinuation implements BooleanSupplier {
        private RiskScanner risk;
        private int symbolId;
        private String instrumentId;
        private int maxUsers;
        private int pendingBefore;
        private long startedAt;
        private long beforeRevision;
        private BooleanSupplier triggers;

        void prepare(
                RiskScanner risk,
                int symbolId,
                String instrumentId,
                int maxUsers,
                int pendingBefore,
                long startedAt,
                long beforeRevision) {
            this.risk = risk;
            this.symbolId = symbolId;
            this.instrumentId = Objects.requireNonNull(instrumentId);
            this.maxUsers = maxUsers;
            this.pendingBefore = pendingBefore;
            this.startedAt = startedAt;
            this.beforeRevision = beforeRevision;
            this.triggers = null;
        }

        void clear() {
            risk = null;
            instrumentId = null;
            triggers = null;
            symbolId = maxUsers = pendingBefore = 0;
            startedAt = beforeRevision = 0;
        }

        @Override
        public boolean getAsBoolean() {
            if (triggers == null) {
                if (risk != null && !risk.poll()) return false;
                if (owner.accountBook().revision() != beforeRevision)
                    owner.requestCommitPublication();
                int remaining = maxUsers - (risk == null ? 0 : risk.completedWork());
                var completedScan = owner.accountBook().riskScan(symbolId);
                triggers =
                        remaining > 0 && completedScan != null && !completedScan.triggerComplete()
                                ? owner.pendingTriggerScan(instrumentId, remaining)
                                : COMPLETE_CONTROL;
            }
            if (!triggers.getAsBoolean()) return false;
            owner.logRiskScan("continuation", instrumentId, maxUsers, pendingBefore, startedAt);
            return true;
        }
    }

    /** 在 Owner 轮询自动减仓工作完成并请求发布的固定续步。 */
    private final class AdlControlContinuation implements BooleanSupplier {
        @Override
        public boolean getAsBoolean() {
            var work = reusableAdlWork;
            if (!work.getAsBoolean()) return false;
            owner.requestCommitPublication();
            return true;
        }
    }

    /** 在 Owner 收集强平结果确认工作并请求发布的固定续步。 */
    private final class LiquidationResolutionControlContinuation implements BooleanSupplier {
        @Override
        public boolean getAsBoolean() {
            var work = reusableResolutionWork;
            if (!work.getAsBoolean()) return false;
            owner.requestCommitPublication();
            return true;
        }
    }

    /** 触发单和算法单直接命令共用的固定槽：账户 Lane 执行变更，Owner 再轮询并收集结果。 */
    private final class TriggerControlContinuation implements BooleanSupplier, IntFunction<Object> {
        private static final byte MUTATION = 1;
        private static final byte TRIGGER_UPSERT = 2;
        private static final byte ALGO_UPSERT = 3;
        private byte kind;
        private long userId, triggerOrderId, arg1, arg2, arg3;
        private boolean flag;
        private String text;
        private TriggerOrderCommands.Mutation mutation;
        private CoreTriggerOrderStateView trigger, secondTrigger;
        private CoreAlgoOrderCommand algo;
        private int symbolId;
        private long positionKey;
        private boolean instrumentSettled;

        void prepareMutation(
                long userId,
                TriggerOrderCommands.Mutation mutation,
                long triggerOrderId,
                long arg1,
                long arg2,
                long arg3,
                boolean flag,
                String text) {
            clear();
            kind = MUTATION;
            this.userId = userId;
            this.mutation = Objects.requireNonNull(mutation);
            this.triggerOrderId = triggerOrderId;
            this.arg1 = arg1;
            this.arg2 = arg2;
            this.arg3 = arg3;
            this.flag = flag;
            this.text = text;
        }

        void prepareTriggerUpsert(
                long userId,
                CoreTriggerOrderStateView trigger,
                int symbolId,
                long positionKey,
                boolean instrumentSettled) {
            clear();
            kind = TRIGGER_UPSERT;
            this.userId = userId;
            this.trigger = Objects.requireNonNull(trigger);
            this.symbolId = symbolId;
            this.positionKey = positionKey;
            this.instrumentSettled = instrumentSettled;
        }

        void prepareAlgoUpsert(
                long userId, CoreAlgoOrderCommand algo, int symbolId, long clusterTimestamp) {
            clear();
            kind = ALGO_UPSERT;
            this.userId = userId;
            this.algo = Objects.requireNonNull(algo);
            this.symbolId = symbolId;
            this.arg1 = clusterTimestamp;
        }

        void clear() {
            kind = 0;
            mutation = null;
            trigger = null;
            secondTrigger = null;
            algo = null;
            text = null;
            userId = triggerOrderId = arg1 = arg2 = arg3 = positionKey = 0;
            flag = instrumentSettled = false;
            symbolId = 0;
        }

        @Override
        public Object apply(int ignoredLaneId) {
            var accountBook = owner.accountBook();
            return switch (kind) {
                case MUTATION ->
                        switch (mutation) {
                            case CANCEL ->
                                    accountBook
                                            .triggerOrders()
                                            .cancelTriggerOrder(userId, triggerOrderId);
                            case CLAIM ->
                                    accountBook
                                            .triggerOrders()
                                            .claimTriggerOrder(triggerOrderId, arg1, arg2, arg3);
                            case COMPLETE ->
                                    accountBook
                                            .triggerOrders()
                                            .completeTriggerOrder(
                                                    triggerOrderId,
                                                    flag,
                                                    arg1,
                                                    Objects.requireNonNullElse(text, ""),
                                                    arg2);
                            case TRAILING ->
                                    accountBook
                                            .triggerOrders()
                                            .updateTrailingTriggerOrder(
                                                    triggerOrderId, arg1, arg2, arg3);
                            case EXPIRE ->
                                    accountBook
                                            .triggerOrders()
                                            .expireTriggerOrder(triggerOrderId, arg1);
                            case RETRY ->
                                    accountBook
                                            .triggerOrders()
                                            .retryTriggerOrder(triggerOrderId, arg1, arg2);
                        };
                case TRIGGER_UPSERT -> {
                    if (secondTrigger == null)
                        accountBook
                                .triggerOrders()
                                .upsertTriggerOrder(
                                        userId, trigger, symbolId, positionKey, instrumentSettled);
                    else
                        accountBook
                                .triggerOrders()
                                .placeOcoPair(
                                        userId,
                                        trigger,
                                        secondTrigger,
                                        symbolId,
                                        positionKey,
                                        instrumentSettled);
                    yield secondTrigger == null
                            ? accountBook.triggerOrder(trigger.triggerOrderId()).view()
                            : java.util.List.of(
                                    accountBook.triggerOrder(trigger.triggerOrderId()).view(),
                                    accountBook
                                            .triggerOrder(secondTrigger.triggerOrderId())
                                            .view());
                }
                case ALGO_UPSERT -> {
                    accountBook.upsertAlgoOrder(userId, algo, symbolId, arg1);
                    yield accountBook.algoOrder(algo.algoOrderId());
                }
                default -> throw new IllegalStateException("unknown trigger continuation");
            };
        }

        @Override
        public boolean getAsBoolean() {
            if (!owner.accountBook().pollControlLanes()) return false;
            Object result =
                    owner.accountBook()
                            .controlLaneResult(
                                    owner.accountBook().topology().accountLaneId(userId));
            if (kind == MUTATION) {
                if (Boolean.TRUE.equals(result)) owner.requestCommitPublication();
            } else if (kind == TRIGGER_UPSERT) {
                owner.requestCommitPublication();
                if (secondTrigger == null)
                    owner.resultBuilder.commandTriggerOrderViews =
                            java.util.List.of((CoreTriggerOrderStateView) result);
                else {
                    @SuppressWarnings("unchecked")
                    var views = (java.util.List<CoreTriggerOrderStateView>) result;
                    owner.resultBuilder.commandTriggerOrderViews = views;
                }
            } else owner.requestCommitPublication();
            return true;
        }
    }
}
