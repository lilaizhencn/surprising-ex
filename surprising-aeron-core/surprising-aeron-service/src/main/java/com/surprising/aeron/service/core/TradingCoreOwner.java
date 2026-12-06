package com.surprising.aeron.service.core;

import static com.surprising.aeron.support.egress.ClusterServiceEgress.NO_SESSION_ID;

import com.surprising.aeron.client.RealtimeOutbox;
import com.surprising.aeron.config.*;
import com.surprising.aeron.model.OwnerLogContext;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.WireMessageKind;
import com.surprising.aeron.service.order.*;
import com.surprising.aeron.service.order.OrderCommandQueue.*;
import com.surprising.aeron.service.realtime.TradingRealtimeBoundary;
import com.surprising.aeron.service.snapshot.SectionedCoreSnapshotCodec;
import com.surprising.aeron.support.ingress.OwnerIngressRing;
import com.surprising.product.api.ProductLine;
import io.aeron.cluster.service.Cluster;
import lombok.Getter;
import lombok.experimental.Accessors;
import lombok.extern.slf4j.Slf4j;

/**
 * 启动步骤 8、交易步骤 1 和 5：在 Owner 线程推进复制命令，并把完成结果交给响应出口。公开的恢复、快照、角色切换和完成通知装配方法供启动层在 Owner
 * 线程调用，不能据此跨线程访问状态。
 */
@Slf4j
public final class TradingCoreOwner {
    private final OrderCommandQueue.PipelineState commandPipeline;

    @Accessors(fluent = true, chain = false)
    @Getter
    private final OwnerIngressRing ingress = new OwnerIngressRing();

    private final CoreRuntimeConfiguration configuration;
    private final ResponseSink responseSink;
    private final TradingRealtimeBoundary realtimeBoundary;
    private final com.surprising.aeron.service.export.CoreProjectionExporter projectionExporter;
    private final com.surprising.aeron.service.export.CoreProjectionTap projectionTap;

    public @FunctionalInterface interface ResponseSink {
        void offer(
                long sessionId,
                CoreMessageHeader header,
                CoreResponse response,
                long committedSequence);
    }

    private final ProductLine productLine;
    private final LaneTopology startupTopology;
    private TradingCore state;
    private OwnerLogContext logContext;
    private final TradingCore.MatchingCommitHandler matchingCommitHandler;
    private static final int DEADLINE_CHECK_MASK = 0x3FF;
    private int deadlineCheckCounter;

    public TradingCoreOwner(ProductLine productLine, ResponseSink responseSink) {
        this(
                productLine,
                responseSink,
                CoreConfiguration.standaloneLaneTopology(),
                CoreRuntimeConfiguration.standalone(),
                RealtimeConfiguration.standalone());
    }

    public TradingCoreOwner(
            ProductLine productLine,
            ResponseSink responseSink,
            LaneTopology startupTopology,
            CoreRuntimeConfiguration configuration,
            RealtimeConfiguration realtimeConfiguration) {
        this(
                productLine,
                responseSink,
                startupTopology,
                configuration,
                realtimeConfiguration,
                null);
    }

    public TradingCoreOwner(
            ProductLine productLine,
            ResponseSink responseSink,
            LaneTopology startupTopology,
            CoreRuntimeConfiguration configuration,
            RealtimeConfiguration realtimeConfiguration,
            com.surprising.aeron.service.export.CoreProjectionExportConfiguration
                    exportConfiguration) {
        this.configuration = java.util.Objects.requireNonNull(configuration);
        CoreGuards.rejectIf(productLine == null, "product line is required");
        this.productLine = productLine;
        this.startupTopology = java.util.Objects.requireNonNull(startupTopology, "startupTopology");
        this.responseSink = java.util.Objects.requireNonNull(responseSink, "response sink");
        this.realtimeBoundary = new TradingRealtimeBoundary(productLine, realtimeConfiguration);
        this.projectionExporter =
                exportConfiguration == null
                        ? null
                        : new com.surprising.aeron.service.export.CoreProjectionExporter(
                                productLine, exportConfiguration);
        this.projectionTap =
                (projectionExporter == null || !projectionExporter.enabled())
                        ? null
                        : new com.surprising.aeron.service.export.CoreProjectionTap(
                                projectionExporter,
                                exportConfiguration.getActivityIntervalMillis());
        commandPipeline = new OrderCommandQueue.PipelineState(configuration.ownerCommandWindow());
        matchingCommitHandler = commandPipeline::completeControlMatching;
    }

    public void start(OwnerLogContext logContext) {
        this.logContext = logContext;
        if (state == null) state = new TradingCore(productLine, startupTopology, configuration);
        commandPipeline.reset();
        log.info("Aeron core role productLine={} role={}", productLine, logContext.role());
        if (projectionTap != null && projectionTap.enabled()) {
            realtimeBoundary.enableProjection(projectionTap::onLiquidation);
            projectionExporter.setLeader(logContext.role() == Cluster.Role.LEADER);
            projectionExporter.start();
            projectionTap.attach(state);
        }
        realtimeBoundary.start(logContext.role(), logContext.position(), state);
    }

    private void retainPendingPreparation() {
        var next = ingress.first();
        commandPipeline.retainPendingPreparation(next == null ? null : next.command());
    }

    private void progressCommands() {
        state.bindOwner();
        OrderCommandQueue.IngressWindow window = commandPipeline.commandWindow();
        if (!commandPipeline.hasCommittingHead() && window.size() != 0) beginCommandCommit();
        if (commandPipeline.hasCommittingHead()) {
            pollCommandCommitBatch(true, OrderCommandQueue.PipelineState.COMPLETION_BATCH_SIZE);
        }
        if (commandPipeline.hasActiveControl()) {
            if (!pollControl()) return;
        }
        int admittedInputs = 0;
        while (admittedInputs < configuration.ownerInputBatchSize()
                && window.size() < window.capacity()
                && !commandPipeline.hasActiveControl()) {
            var next = ingress.first();
            if (next == null) break;
            if (commandPipeline.isIngressBlocked(next.command())) break;
            commandPipeline.clearBlockedIngress();
            logContext.timestamp(next.timestamp());
            logContext.position(next.position());
            if (!next.ownerObserved()) next.ownerObserved(true);
            boolean eligible = state.prepareClusterPipelineScope(next.command(), window);
            boolean retry =
                    eligible
                            && !state.pendingMatching().isEmpty()
                            && state.matchingSequence(
                                            next.command().header().commandIdMsb(),
                                            next.command().header().commandIdLsb())
                                    != 0;
            int prefix = !eligible || retry ? window.size() : window.conflictingPrefixSize();
            if (prefix != 0 && window.size() != 0) {
                if (!commandPipeline.hasCommittingHead()) beginCommandCommit();
                if (pollCommandCommitBatch(
                                true, OrderCommandQueue.PipelineState.COMPLETION_BATCH_SIZE)
                        > 0) {
                    retry =
                            eligible
                                    && !state.pendingMatching().isEmpty()
                                    && state.matchingSequence(
                                                    next.command().header().commandIdMsb(),
                                                    next.command().header().commandIdLsb())
                                            != 0;
                    prefix = !eligible || retry ? window.size() : window.conflictingPrefixSize();
                }
            }
            if (prefix != 0) {
                commandPipeline.rememberBlockedIngress(next.command(), prefix);
                if (!commandPipeline.hasCommittingHead() && window.size() != 0)
                    beginCommandCommit();
                break;
            }
            if (!eligible) {
                commandPipeline.beginControl(next);
                state.assertClusterCallbackComplete();
                beginCapture(next.position(), next.timestamp());
                if (projectionTap != null) projectionTap.beginControlCommand(state, next.command());
                commandPipeline.startProgressDeadline();
                commandPipeline.controlResponse(
                        state.applyDecodedCommand(
                                next.command(),
                                next.timestamp(),
                                next.position(),
                                window.decodedIfPresent(next.command()),
                                false,
                                next.fingerprint()));
                commandPipeline.recordControlProgress();
                boolean matching =
                        TradingCore.isMatchingCommand(next.command().header().messageType());
                commandPipeline.rememberMatchingResponseSequence(
                        matching
                                ? state.matchingSequence(
                                        next.command().header().commandIdMsb(),
                                        next.command().header().commandIdLsb())
                                : 0L);
                pollControl();
                break;
            }
            if (window.size() == 0) state.assertClusterCallbackComplete();
            var entry =
                    window.add(next.sessionId(), next.command(), next.timestamp(), next.position());
            var fingerprint = next.fingerprint();
            ingress.remove();
            CoreResponse result =
                    state.applyDecodedCommand(
                            entry.request,
                            entry.timestamp,
                            entry.position,
                            window.decoded(entry.request),
                            true,
                            fingerprint);
            long sequence =
                    result != null
                                    && result.resultCode()
                                            == com.surprising.aeron.protocol.CoreResultCode
                                                    .MATCHING_PENDING
                            ? result.committedCoreSequence()
                            : 0;
            window.bindSequence(entry, sequence);
            entry.response = sequence == 0 ? result : null;
            admittedInputs++;
            commandPipeline.recordOrderCheck();
        }
        if (!commandPipeline.hasCommittingHead() && window.size() != 0) beginCommandCommit();
    }

    private void beginCapture(long position, long timestamp) {
        if (realtimeBoundary.enabled()) realtimeBoundary.beginCapture(state, position, timestamp);
    }

    private void beginCommandCommit() {
        commandPipeline.beginHeadCommit();
        var last = commandPipeline.committingHead();
        beginCapture(last.position, last.timestamp);
        if (projectionTap != null) projectionTap.beginPipelinedCommit();
        commandPipeline.startProgressDeadline();
    }

    private int pollCommandCommitBatch(boolean advanceMatching, int maxBatch) {
        int committedCount = 0;
        OrderCommandQueue.IngressWindow window = commandPipeline.commandWindow();
        while (committedCount < maxBatch) {
            if (!commandPipeline.hasCommittingHead()) {
                if (window.size() == 0) break;
                beginCommandCommit();
            }
            var last = commandPipeline.committingHead();
            long dispatchThrough = Math.max(last.sequence, window.lastMatchingSequence());
            boolean adv = advanceMatching || committedCount == 0;
            if (!adv && last.sequence != 0) {
                adv =
                        !state.commits.matchingCommitReady(
                                state.pendingMatching().get(last.sequence));
            }
            if (last.sequence != 0) {
                CoreResponse terminalResponse =
                        state.commits.commitReadyMatchingHead(
                                last.timestamp, last.position, last.sequence, dispatchThrough, adv);
                if (terminalResponse == null) {
                    checkProgressDeadline();
                    break;
                }
                CoreGuards.rejectStateIf(
                        last.response != null, "duplicate pipeline terminal response");
                last.response = terminalResponse;
            }
            if (window.size() == 1) state.assertClusterCallbackComplete();
            if (realtimeBoundary.enabled()) {
                var projectionFrames =
                        realtimeBoundary.commitAndDrainProjection(state, last.position);
                if (projectionTap != null) {
                    projectionTap.commitCommand(
                            state,
                            last.request,
                            last.response,
                            last.position,
                            last.timestamp,
                            projectionFrames);
                }
            }
            CoreGuards.rejectStateIf(last.response == null, "missing pipeline terminal response");
            if (last.sessionId != NO_SESSION_ID)
                offerResponse(last.sessionId, last.request, last.response);
            commandPipeline.finishHeadCommit();
            committedCount++;
            advanceMatching = false;
        }
        if (window.size() == 0 && realtimeBoundary.enabled())
            progressRealtimeReads(System.nanoTime());
        return committedCount;
    }

    private boolean pollControl() {
        OwnerIngressRing.Entry activeControl = commandPipeline.activeControl();
        var request = activeControl.command();
        if (state.directCommand.active()) {
            commandPipeline.controlResponse(state.directCommand.poll());
            if (commandPipeline.controlResponse() == null) {
                checkProgressDeadline();
                return false;
            }
        }
        state.commits.commitReadyMatching(
                OrderCommandQueue.PipelineState.COMPLETION_BATCH_SIZE,
                activeControl.timestamp(),
                activeControl.position(),
                false,
                matchingCommitHandler);
        if (state.pendingMatching().firstSequence() != 0) {
            checkProgressDeadline();
            return false;
        }
        if (commandPipeline.hasMatchingResponseSequence()) {
            CoreGuards.rejectStateIf(
                    commandPipeline.matchingResponse() == null, "missing terminal callback result");
            commandPipeline.controlResponse(commandPipeline.matchingResponse());
        }
        if (state.bookQueries.hasPendingQueries()
                && state.bookQueries.hasPendingQuery(request.header().commandId())) {
            CoreResponse result = state.bookQueries.takeQueryResult(request.header().commandId());
            if (result == null) {
                checkProgressDeadline();
                return false;
            }
            commandPipeline.controlResponse(result);
        }
        state.assertClusterCallbackComplete();
        if (realtimeBoundary.enabled()) {
            var projectionFrames =
                    realtimeBoundary.commitAndDrainProjection(state, activeControl.position());
            if (projectionTap != null) {
                projectionTap.commitCommand(
                        state,
                        request,
                        commandPipeline.controlResponse(),
                        activeControl.position(),
                        activeControl.timestamp(),
                        projectionFrames);
            }
        }
        if (activeControl.sessionId() != NO_SESSION_ID) {
            offerResponse(activeControl.sessionId(), request, commandPipeline.controlResponse());
        }
        commandPipeline.finishControl();
        ingress.remove();
        if (commandPipeline.commandWindow().decodedIfPresent(request) != null)
            commandPipeline.commandWindow().releaseDecoded();
        request.releaseDecoderSlot();
        commandPipeline.recordControlProgress();
        return true;
    }

    private void checkProgressDeadline() {
        if (Thread.currentThread().isInterrupted())
            throw new IllegalStateException(
                    "asynchronous command progress interrupted: " + stalledCommandDiagnostics());
        if ((deadlineCheckCounter++ & DEADLINE_CHECK_MASK) == 0
                && System.nanoTime() - commandPipeline.progressDeadline() >= 0)
            throw new IllegalStateException(
                    "asynchronous command progress timed out: " + stalledCommandDiagnostics());
    }

    String stalledCommandDiagnostics() {
        var window = commandPipeline.commandWindow();
        var head = window == null || window.size() == 0 ? null : window.get(0);
        var pending = state.pendingMatching().head();
        var ingressHead = ingress.first();
        var control = commandPipeline.activeControl();
        return "window="
                + (window == null ? 0 : window.size())
                + " ingress="
                + ingress.size()
                + " control="
                + (control == null
                        ? "none"
                        : control.command().header().messageType()
                                + "/"
                                + control.command().header().commandId())
                + " head="
                + (head == null
                        ? "none"
                        : head.sequence
                                + "/"
                                + head.request.header().messageType()
                                + "/"
                                + head.request.header().commandId())
                + " pending="
                + (pending == null
                        ? "none"
                        : pending.sequence()
                                + "/"
                                + pending.command().header().messageType()
                                + "/"
                                + pending.matchingLifecycleName())
                + " ingressHead="
                + (ingressHead == null || ingressHead.command() == null
                        ? "none"
                        : ingressHead.command().header().messageType()
                                + "/"
                                + ingressHead.command().header().commandId())
                + " controlLanes="
                + state.accountBook.controlLaneDiagnostics()
                + " completionAvailable="
                + ownerCompletionAvailable()
                + " localMatchingWork="
                + state.matchingProgress.hasLocalMatchingWork()
                + " drainWork="
                + state.matchingProgress.hasDrainWork();
    }

    private void finishSnapshotPrefix(long deadline) {
        while (hasCommandIngress()
                || commandPipeline.hasActiveControl()
                || commandPipeline.commandWindow().size() != 0) {
            progressCommands();
            idleCommand(deadline);
        }
    }

    public int pendingCommandCount() {
        return ingress.size() + commandPipeline.commandWindow().size();
    }

    private boolean hasCommandIngress() {
        return ingress.first() != null;
    }

    int commandWindowSize() {
        return commandPipeline.commandWindow().size();
    }

    public int commandWindowHighWaterMark() {
        return commandPipeline.commandWindowHighWaterMark();
    }

    OrderCommandQueue.IngressWindow commandWindow() {
        return commandPipeline.commandWindow();
    }

    private void idleCommand(long deadline) {
        if (Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline) {
            // 这是运行时故障，不是复制的业务拒绝，也不能转换成延迟完成。
            throw new IllegalStateException(
                    "cluster log callback completion interrupted or timed out: "
                            + stalledCommandDiagnostics());
        }
        Thread.onSpinWait();
    }

    public byte[] captureSnapshot(long snapshotId) {
        return captureSnapshot(snapshotId, snapshotDeadline());
    }

    byte[] captureSnapshot(long snapshotId, long deadlineNanos) {
        return captureSnapshotSections(snapshotId, deadlineNanos).toByteArray();
    }

    public SectionedCoreSnapshotCodec.SectionedSnapshot captureSnapshotSections(long snapshotId) {
        return captureSnapshotSections(snapshotId, snapshotDeadline());
    }

    private long snapshotDeadline() {
        return Math.addExact(
                System.nanoTime(),
                java.util.concurrent.TimeUnit.SECONDS.toNanos(
                        configuration.snapshotTimeoutSeconds()));
    }

    private SectionedCoreSnapshotCodec.SectionedSnapshot captureSnapshotSections(
            long snapshotId, long deadlineNanos) {
        finishSnapshotPrefix(deadlineNanos);
        state.assertClusterCallbackComplete();
        state.snapshots.beginSnapshot(snapshotId, deadlineNanos);
        while (true) {
            SectionedCoreSnapshotCodec.SectionedSnapshot snapshot =
                    state.snapshots.pollSnapshotSections(
                            logContext == null ? 0 : logContext.timestamp(),
                            logContext == null ? 0 : logContext.position(),
                            System.nanoTime());
            if (snapshot != null) return snapshot;
            Thread.onSpinWait();
        }
    }

    public void roleChange(Cluster.Role newRole) {
        if (projectionExporter != null)
            projectionExporter.setLeader(newRole == Cluster.Role.LEADER);
        realtimeBoundary.roleChange(newRole);
        log.info("Aeron core role-change productLine={} role={}", productLine, newRole);
    }

    private int progressRealtimeReads(long nowNs) {
        return realtimeBoundary.poll(state, logContext.timestamp(), nowNs);
    }

    public void terminate() {
        log.info(
                "Aeron core command-window productLine={} {}",
                productLine,
                commandPipeline.terminationSummary());
        this.logContext = null;
        if (projectionExporter != null) projectionExporter.close();
        realtimeBoundary.close();
        try {
            if (state != null) state.close();
        } finally {
            // 关闭时先结束 Matcher 和账户工作线程，再释放它们仍可能借用的解码输入。
            commandPipeline.clearCommandContainers();
            ingress.discard();
            state = null;
        }
    }

    boolean ownerCompletionAvailable() {
        return state != null && state.hasCompletedLaneCommit();
    }

    public int pollCommands() {
        long before = commandPipeline.commandProgress();
        long matchingBefore = state.pendingMatching().dispatchRevision();
        try {
            progressCommands();
            int realtimeWork =
                    pendingCommandCount() == 0 && realtimeBoundary.enabled()
                            ? progressRealtimeReads(System.nanoTime())
                            : 0;
            return (before != commandPipeline.commandProgress()
                                    || matchingBefore != state.pendingMatching().dispatchRevision()
                            ? 1
                            : 0)
                    + realtimeWork;
        } catch (org.agrona.concurrent.AgentTerminationException fatal) {
            throw fatal;
        } catch (RuntimeException failure) {
            throw new org.agrona.concurrent.AgentTerminationException(failure);
        } finally {
            retainPendingPreparation();
        }
    }

    public void finishCommands() {
        finishSnapshotPrefix(snapshotDeadline());
    }

    public TradingCore state() {
        CoreGuards.rejectStateIf(state == null, "clustered service is not started");
        return state;
    }

    public void attachRealtime(
            RealtimeOutbox outbox, TradingRealtimeBoundary.StateCapture capture) {
        realtimeBoundary.attach(outbox, capture, state);
    }

    public void releaseResponse(CoreResponse response) {
        if (state != null) state.releaseResponse(response);
    }

    void restoreSnapshot(byte[] snapshot) {
        replaceState(
                SectionedCoreSnapshotCodec.decodePassive(
                        snapshot, productLine, configuration, startupTopology));
    }

    public void restoreSnapshot(
            com.surprising.aeron.service.snapshot.SectionedCoreSnapshotRecovery recovery) {
        CoreGuards.rejectIf(recovery == null, "snapshot recovery is null");
        replaceState(recovery.decodePassive(productLine, configuration, startupTopology));
    }

    private void replaceState(TradingCore restored) {
        state.close();
        state = restored;
        if (projectionTap != null) projectionTap.attach(state);
        realtimeBoundary.rebindState(state);
    }

    private void offerResponse(long sessionId, CoreMessage request, CoreResponse response) {
        publishResponse(responseSink, sessionId, request, response, state.committedCoreSequence());
    }

    public static void publishResponse(
            ResponseSink sink,
            long sessionId,
            CoreMessage request,
            CoreResponse response,
            long committedSequence) {
        CoreMessageHeader header = request.responseHeader(responseType(request.header()));
        sink.offer(sessionId, header, response, committedSequence);
    }

    static CoreMessageType responseType(CoreMessageHeader requestHeader) {
        return switch (requestHeader.messageType()) {
            case USER_STATE_QUERY -> CoreMessageType.USER_STATE_RESULT;
            case ORDER_STATE_QUERY, CLIENT_ORDER_STATE_QUERY -> CoreMessageType.ORDER_STATE_RESULT;
            case BOOK_STATE_QUERY -> CoreMessageType.BOOK_STATE_RESULT;
            case ORDER_BOOK_BOOTSTRAP_QUERY -> CoreMessageType.ORDER_BOOK_BOOTSTRAP_RESULT;
            case LIQUIDATION_WORK_QUERY -> CoreMessageType.LIQUIDATION_WORK_RESULT;
            case USER_OPEN_ORDERS_QUERY -> CoreMessageType.USER_OPEN_ORDERS_RESULT;
            case TRIGGER_ORDER_QUERY -> CoreMessageType.TRIGGER_ORDER_RESULT;
            case USER_OPEN_TRIGGER_ORDERS_QUERY -> CoreMessageType.USER_OPEN_TRIGGER_ORDERS_RESULT;
            case FUNDING_PROGRESS_QUERY -> CoreMessageType.FUNDING_PROGRESS_RESULT;
            case SETTLEMENT_PROGRESS_QUERY -> CoreMessageType.SETTLEMENT_PROGRESS_RESULT;
            case COMMAND_RESULT_QUERY -> CoreMessageType.COMMAND_RESULT_RESULT;
            case RISK_SCAN_CONTROL_QUERY -> CoreMessageType.RISK_SCAN_CONTROL_RESULT;
            case INSTRUMENT_MAINTENANCE_QUERY -> CoreMessageType.INSTRUMENT_MAINTENANCE_RESULT;
            default ->
                    requestHeader.kind() == WireMessageKind.QUERY
                            ? CoreMessageType.STATE_HASH_RESULT
                            : CoreMessageType.COMMAND_RESULT;
        };
    }
}
