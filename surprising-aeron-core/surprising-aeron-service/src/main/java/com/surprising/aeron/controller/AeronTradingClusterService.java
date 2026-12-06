package com.surprising.aeron.controller;

import com.surprising.aeron.config.*;
import com.surprising.aeron.model.OwnerLogContext;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.WireMessageKind;
import com.surprising.aeron.service.core.TradingCoreOwner;
import com.surprising.aeron.service.snapshot.SectionedCoreSnapshotCodec;
import com.surprising.aeron.support.egress.ClusterServiceEgress;
import com.surprising.aeron.support.ingress.*;
import com.surprising.product.api.ProductLine;
import io.aeron.*;
import io.aeron.cluster.codecs.CloseReason;
import io.aeron.cluster.service.*;
import io.aeron.logbuffer.Header;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;
import lombok.extern.slf4j.Slf4j;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.*;

/** Aeron Cluster 生命周期与交易命令内联推进器，在 Aeron 容器服务线程直接驱动命令生命周期。 */
@Slf4j
public final class AeronTradingClusterService implements ClusteredService {
    private static final long DEADLINE_NS = 30_000_000_000L;
    private static final boolean DUTY_CYCLE_METRICS =
            Boolean.getBoolean("surprising.aeron.metrics.duty-cycle");
    private static final long DUTY_REPORT_INTERVAL_NS = TimeUnit.SECONDS.toNanos(5);
    private long dutyWindowStartNs;
    private long dutyBusinessNanos;
    private long dutyMessages;
    private long dutyBgBusyCalls;
    private long dutyBgIdleCalls;
    private final long snapshotTimeoutNanos;
    private final int maximumSnapshotBytes;
    private final ClusterServiceEgress egress;
    private final TradingCoreOwner coreOwner;
    private final OwnerIngressRing input;
    private final TradingCpuAffinity affinityConfiguration;
    private TradingCpuAffinity.Binding cpuAffinity;
    private volatile Throwable failure;
    private volatile boolean started;
    private OwnerLogContext logContext;
    private long ownerEpoch;
    private final CoreMessageFlyweightDecoder messageDecoder;
    private final CommandFingerprint.Calculator fingerprints = new CommandFingerprint.Calculator();
    private Cluster cluster;
    private final List<ClusterRoleChangeListener> roleChangeListeners;

    public AeronTradingClusterService(
            ClusterTopology topology,
            ClusterServiceEgress egress,
            TradingCpuAffinity affinity,
            LaneTopology laneTopology,
            CoreRuntimeConfiguration configuration,
            RealtimeConfiguration realtimeConfiguration,
            List<ClusterRoleChangeListener> roleChangeListeners,
            com.surprising.aeron.service.export.CoreProjectionExportConfiguration
                    exportConfiguration) {
        this(
                topology.productLine(),
                egress,
                affinity,
                laneTopology,
                configuration,
                realtimeConfiguration,
                roleChangeListeners,
                exportConfiguration);
    }

    public AeronTradingClusterService(
            ClusterTopology topology,
            ClusterServiceEgress egress,
            TradingCpuAffinity affinity,
            LaneTopology laneTopology,
            CoreRuntimeConfiguration configuration,
            RealtimeConfiguration realtimeConfiguration,
            List<ClusterRoleChangeListener> roleChangeListeners) {
        this(
                topology.productLine(),
                egress,
                affinity,
                laneTopology,
                configuration,
                realtimeConfiguration,
                roleChangeListeners,
                null);
    }

    public AeronTradingClusterService(
            ClusterTopology topology,
            ClusterServiceEgress egress,
            TradingCpuAffinity affinity,
            LaneTopology laneTopology,
            CoreRuntimeConfiguration configuration,
            RealtimeConfiguration realtimeConfiguration) {
        this(
                topology.productLine(),
                egress,
                affinity,
                laneTopology,
                configuration,
                realtimeConfiguration,
                null,
                null);
    }

    public AeronTradingClusterService(
            ProductLine productLine,
            ClusterServiceEgress egress,
            TradingCpuAffinity affinity,
            LaneTopology laneTopology,
            CoreRuntimeConfiguration configuration,
            RealtimeConfiguration realtimeConfiguration) {
        this(
                productLine,
                egress,
                affinity,
                laneTopology,
                configuration,
                realtimeConfiguration,
                null,
                null);
    }

    public AeronTradingClusterService(
            ProductLine productLine,
            ClusterServiceEgress egress,
            TradingCpuAffinity affinity,
            LaneTopology laneTopology,
            CoreRuntimeConfiguration configuration,
            RealtimeConfiguration realtimeConfiguration,
            List<ClusterRoleChangeListener> roleChangeListeners) {
        this(
                productLine,
                egress,
                affinity,
                laneTopology,
                configuration,
                realtimeConfiguration,
                roleChangeListeners,
                null);
    }

    public AeronTradingClusterService(
            ProductLine productLine,
            ClusterServiceEgress egress,
            TradingCpuAffinity affinity,
            LaneTopology laneTopology,
            CoreRuntimeConfiguration configuration,
            RealtimeConfiguration realtimeConfiguration,
            List<ClusterRoleChangeListener> roleChangeListeners,
            com.surprising.aeron.service.export.CoreProjectionExportConfiguration
                    exportConfiguration) {
        this.affinityConfiguration = java.util.Objects.requireNonNull(affinity);
        this.egress = java.util.Objects.requireNonNull(egress);
        this.snapshotTimeoutNanos =
                TimeUnit.SECONDS.toNanos(configuration.snapshotTimeoutSeconds());
        this.maximumSnapshotBytes = configuration.snapshot().maxBytes();
        this.messageDecoder = new CoreMessageFlyweightDecoder(configuration.decoderCacheSlots());
        this.coreOwner =
                new TradingCoreOwner(
                        productLine,
                        this::publishResponse,
                        laneTopology,
                        configuration,
                        realtimeConfiguration,
                        exportConfiguration);
        this.input = coreOwner.ingress();
        this.roleChangeListeners =
                roleChangeListeners != null ? List.copyOf(roleChangeListeners) : List.of();
    }

    @Override
    public void onStart(Cluster cluster, Image snapshot) {
        this.cluster = cluster;
        failure = null;
        ownerEpoch = 0;
        messageDecoder.reset();
        egress.start(cluster);
        logContext = new OwnerLogContext(cluster.role(), cluster.time(), cluster.logPosition());
        coreOwner.start(logContext);
        var recovery = readSnapshot(snapshot, cluster);
        if (recovery != null) coreOwner.restoreSnapshot(recovery);
        // 先启动所有工作资源，再收窄当前服务线程 CPU mask，避免 Ledger 等线程继承单核限制。
        coreOwner.state().activate(affinityConfiguration);
        cpuAffinity = affinityConfiguration.owner();
        started = true;
        if (!roleChangeListeners.isEmpty()) {
            for (ClusterRoleChangeListener listener : roleChangeListeners) {
                try {
                    listener.onRoleChanged(cluster.role());
                } catch (Throwable t) {
                    log.warn("Cluster role change listener failed on start: {}", t.getMessage());
                }
            }
        }
    }

    @Override
    public void onSessionMessage(
            ClientSession session,
            long timestamp,
            DirectBuffer buffer,
            int offset,
            int length,
            Header header) {
        long startedNs = DUTY_CYCLE_METRICS ? System.nanoTime() : 0L;
        try {
            // TransportSession.close() 只记下请求， 这里在 Cluster 回调线程中真正关闭 Aeron ClientSession，再处理新消息。
            egress.flushSessionClosures();
            CoreMessage command;
            try {
                command = messageDecoder.decodeBorrowed(buffer, offset, length);
            } catch (IllegalArgumentException invalid) {
                // 非法帧直接丢弃，不进入 Owner 命令队列。
                return;
            }
            // 只有业务命令才计算指纹，用于命令幂等/冲突识别。
            try {
                enqueue(
                        command,
                        session == null
                                ? ClusterServiceEgress.NO_SESSION_ID
                                : egress.transportSession(session).id(),
                        timestamp,
                        header.position(),
                        command.header().kind() == WireMessageKind.COMMAND
                                ? fingerprints.ofBorrowed(command)
                                : null);
            } catch (RuntimeException | Error fail) {
                command.releaseDecoderSlot();
                throw fail;
            }
        } finally {
            if (DUTY_CYCLE_METRICS) {
                long nowNs = System.nanoTime();
                if (dutyWindowStartNs == 0L) dutyWindowStartNs = startedNs;
                dutyBusinessNanos += Math.max(0L, nowNs - startedNs);
                dutyMessages++;
                if ((dutyMessages & 0x3FFL) == 0L
                        && nowNs - dutyWindowStartNs >= DUTY_REPORT_INTERVAL_NS) {
                    reportDutyCycle(nowNs);
                }
            }
        }
    }

    public void enqueue(
            CoreMessage command,
            long sessionId,
            long timestamp,
            long position,
            CommandFingerprint fingerprint) {
        checkFailure();
        if (input.offer(command, sessionId, timestamp, position, fingerprint)) {
            if (started) pollCommands();
            return;
        }
        // 输入环满时，先在当前线程尝试推进排空已有就绪命令。
        if (started) pollCommands();
        long startedNs = System.nanoTime();
        long deadline = startedNs + DEADLINE_NS;
        boolean reported = false;
        while (true) {
            awaitProgress(deadline);
            checkFailure();
            if (input.offer(command, sessionId, timestamp, position, fingerprint)) {
                if (started) pollCommands();
                return;
            }
            if (!reported && System.nanoTime() - startedNs >= TimeUnit.SECONDS.toNanos(5)) {
                log.error(
                        "Core owner input has made no capacity for 5 seconds queued={}"
                                + " ownerFailure={}",
                        input.size(),
                        failure);
                reported = true;
            }
        }
    }

    public int pollCommands() {
        checkFailure();
        if (!started) return 0;
        try {
            return coreOwner.pollCommands();
        } catch (Throwable fatal) {
            failure = fatal;
            throw fatal;
        }
    }

    public int drainResponses() {
        int work = 0;
        if (started) work = pollCommands();
        return work + egress.drainResponses();
    }

    @Override
    public void onSessionOpen(ClientSession session, long timestamp) {
        checkFailure();
        if (session != null) egress.transportSession(session);
        egress.flushSessionClosures();
    }

    @Override
    public void onSessionClose(ClientSession session, long timestamp, CloseReason reason) {
        egress.closeSession(session);
        checkFailure();
    }

    @Override
    public void onTimerEvent(long correlationId, long timestamp) {
        checkFailure();
    }

    @Override
    public int doBackgroundWork(long nowNs) {
        checkFailure();
        try {
            if (!DUTY_CYCLE_METRICS) {
                return drainResponses();
            }
            long startedNs = System.nanoTime();
            int work = drainResponses();
            long finishedNs = System.nanoTime();
            if (dutyWindowStartNs == 0L) dutyWindowStartNs = startedNs;
            if (work > 0) {
                dutyBusinessNanos += Math.max(0L, finishedNs - startedNs);
                dutyBgBusyCalls++;
            } else {
                dutyBgIdleCalls++;
            }
            if (finishedNs - dutyWindowStartNs >= DUTY_REPORT_INTERVAL_NS) {
                reportDutyCycle(finishedNs);
            }
            return work;
        } catch (RuntimeException fatal) {
            throw new AgentTerminationException(fatal);
        }
    }

    private void reportDutyCycle(long nowNs) {
        long elapsedNs = Math.max(1L, nowNs - dutyWindowStartNs);
        double dutyPct = (dutyBusinessNanos * 100.0) / elapsedNs;
        double msgPerSec = (dutyMessages * 1_000_000_000.0) / elapsedNs;
        double avgNs = dutyMessages > 0 ? (double) dutyBusinessNanos / dutyMessages : 0.0;
        log.info(
                "coreDutyCycle elapsedNanos={} businessNanos={} dutyCyclePct={} messages={}"
                        + " msgPerSec={} avgBusinessNanosPerMsg={} bgBusyCalls={} bgIdleCalls={}",
                elapsedNs,
                dutyBusinessNanos,
                String.format(java.util.Locale.ROOT, "%.2f", dutyPct),
                dutyMessages,
                String.format(java.util.Locale.ROOT, "%.1f", msgPerSec),
                String.format(java.util.Locale.ROOT, "%.1f", avgNs),
                dutyBgBusyCalls,
                dutyBgIdleCalls);
        dutyWindowStartNs = nowNs;
        dutyBusinessNanos = 0L;
        dutyMessages = 0L;
        dutyBgBusyCalls = 0L;
        dutyBgIdleCalls = 0L;
    }

    @Override
    public void onRoleChange(Cluster.Role role) {
        onRoleChange(role, egress.onRoleChange(role));
    }

    public void onRoleChange(Cluster.Role role, long nextEpoch) {
        checkFailure();
        if (started) coreOwner.finishCommands();
        if (logContext != null) logContext.role(role);
        ownerEpoch = nextEpoch;
        coreOwner.roleChange(role);
        if (!roleChangeListeners.isEmpty()) {
            for (ClusterRoleChangeListener listener : roleChangeListeners) {
                try {
                    listener.onRoleChanged(role);
                } catch (Throwable t) {
                    log.warn("Cluster role change listener failed: {}", t.getMessage());
                }
            }
        }
    }

    @Override
    public void onNewLeadershipTermEvent(
            long termId,
            long logPosition,
            long timestamp,
            long termBaseLogPosition,
            int leaderMemberId,
            int logSessionId,
            TimeUnit timeUnit,
            int appVersion) {
        egress.leadershipTerm(termId);
        checkFailure();
    }

    @Override
    public void onTakeSnapshot(ExclusivePublication publication) {
        drainResponses();
        checkFailure();
        if (logContext != null) {
            logContext.position(cluster.logPosition());
            logContext.timestamp(cluster.time());
        }
        var snapshot = coreOwner.captureSnapshotSections(Math.max(1, cluster.logPosition()));
        writeSnapshot(snapshot, publication, this::awaitProgress);
    }

    public byte[] captureSnapshot() {
        return captureSnapshot(
                cluster != null ? cluster.logPosition() : 1, cluster != null ? cluster.time() : 0);
    }

    public byte[] captureSnapshot(long position, long timestamp) {
        checkFailure();
        if (logContext != null) {
            logContext.position(position);
            logContext.timestamp(timestamp);
        }
        return coreOwner.captureSnapshot(Math.max(1, position));
    }

    public SectionedCoreSnapshotCodec.SectionedSnapshot captureSnapshotSections(
            long position, long timestamp) {
        checkFailure();
        if (logContext != null) {
            logContext.position(position);
            logContext.timestamp(timestamp);
        }
        return coreOwner.captureSnapshotSections(Math.max(1, position));
    }

    @Override
    public void onTerminate(Cluster ignored) {
        try {
            coreOwner.terminate();
        } catch (Throwable fatal) {
            if (failure == null) failure = fatal;
        } finally {
            if (cpuAffinity != null) {
                try {
                    cpuAffinity.close();
                } catch (Throwable fatal) {
                    if (failure == null) failure = fatal;
                }
                cpuAffinity = null;
            }
            input.discard();
            egress.clear();
            cluster = null;
        }
    }

    public void checkFailure() {
        if (failure != null) throw new AgentTerminationException(failure);
    }

    private void publishResponse(
            long sessionId,
            CoreMessageHeader header,
            CoreResponse response,
            long committedSequence) {
        egress.publishResponse(
                coreOwner, sessionId, header, response, committedSequence, ownerEpoch);
    }

    private void awaitProgress(long deadline) {
        checkFailure();
        if (Thread.currentThread().isInterrupted() || System.nanoTime() > deadline) {
            throw new AgentTerminationException("cluster command progress timed out");
        }
        if (started) pollCommands();
        egress.drainResponses();
        if (cluster != null && cluster.idleStrategy() != null) {
            cluster.idleStrategy().idle();
            return;
        }
        Thread.onSpinWait();
    }

    private com.surprising.aeron.service.snapshot.SectionedCoreSnapshotRecovery readSnapshot(
            Image image, Cluster cluster) {
        if (image == null) return null;
        var recovery =
                new com.surprising.aeron.service.snapshot.SectionedCoreSnapshotRecovery(
                        maximumSnapshotBytes);
        long deadline = System.nanoTime() + snapshotTimeoutNanos;
        while (!image.isEndOfStream()) {
            int work =
                    image.poll(
                            (buffer, offset, length, header) ->
                                    recovery.accept(buffer, offset, length),
                            10);
            CoreGuards.rejectStateIf(System.nanoTime() > deadline, "snapshot recovery deadline");
            cluster.idleStrategy().idle(work);
        }
        return recovery;
    }

    private void writeSnapshot(
            SectionedCoreSnapshotCodec.SectionedSnapshot snapshot,
            ExclusivePublication publication,
            LongConsumer awaitProgress) {
        long deadline = System.nanoTime() + snapshotTimeoutNanos;
        for (byte[] chunk : snapshot.chunks()) {
            var buffer = new UnsafeBuffer(chunk);
            for (int offset = 0; offset < chunk.length; ) {
                int length = Math.min(publication.maxPayloadLength(), chunk.length - offset);
                long result = publication.offer(buffer, offset, length);
                if (result >= 0) {
                    offset += length;
                } else {
                    if (result != Publication.BACK_PRESSURED
                            && result != Publication.ADMIN_ACTION
                            && result != Publication.NOT_CONNECTED)
                        throw new IllegalStateException("snapshot publication failed: " + result);
                    CoreGuards.rejectStateIf(
                            System.nanoTime() > deadline, "snapshot publication deadline");
                    awaitProgress.accept(deadline);
                }
            }
        }
    }

    public TradingCoreOwner coreOwner() {
        return coreOwner;
    }

    public ClusterServiceEgress egress() {
        return egress;
    }

    public OwnerIngressRing ingress() {
        return input;
    }

    public OwnerLogContext logContext() {
        return logContext;
    }
}
