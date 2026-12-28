package com.surprising.aeron.bootstrap;

import com.surprising.aeron.cluster.AeronClusterEventHandler;
import com.surprising.aeron.config.*;
import com.surprising.aeron.config.CoreTransportConfiguration.ServiceIdleStrategy;
import io.aeron.archive.*;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.*;
import io.aeron.cluster.service.ClusteredServiceContainer;
import io.aeron.driver.MediaDriver;
import io.aeron.exceptions.AeronException;
import java.io.File;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.agrona.ErrorHandler;
import org.agrona.concurrent.*;

/**
 * 启动步骤 3–5：拥有单节点 Aeron 资源的创建、启动、等待与逆序关闭。参数 topology：本节点固定的地址与目录配置 参数 clusteredService：负责把 Cluster
 * 回调交给交易 Owner 的服务。
 */
@Slf4j
@RequiredArgsConstructor
public final class AeronCoreLifecycle {
    private final ClusterTopology topology;
    private final AeronClusterEventHandler clusteredService;
    private final CoreTransportConfiguration transport;
    private final ShutdownSignalBarrier barrier = new ShutdownSignalBarrier();

    @SuppressWarnings("try")
    public void startAndAwaitShutdown() {
        Supplier<IdleStrategy> serviceIdleStrategy =
                serviceIdleStrategySupplier(transport.service().idleStrategy());
        File nodeDirectory = topology.nodeDirectory().toFile();
        String aeronDirectoryName = topology.aeronDirectoryName();
        MediaDriver.Context mediaDriverContext =
                new MediaDriver.Context()
                        .aeronDirectoryName(aeronDirectoryName)
                        .threadingMode(transport.core().threadingMode())
                        .clientLivenessTimeoutNs(coreClientLivenessTimeoutNs())
                        .publicationUnblockTimeoutNs(corePublicationUnblockTimeoutNs())
                        .termBufferSparseFile(false)
                        .errorHandler(errorHandler("media-driver"));
        AeronArchive.Context replicationArchiveContext =
                new AeronArchive.Context()
                        .controlResponseChannel("aeron:udp?endpoint=" + topology.hostname() + ":0");
        Archive.Context archiveContext =
                new Archive.Context()
                        .aeronDirectoryName(aeronDirectoryName)
                        .archiveDir(new File(nodeDirectory, "archive"))
                        .controlChannel(topology.archiveControlChannel())
                        .archiveClientContext(replicationArchiveContext)
                        .localControlChannel(transport.archiveLocalControlChannel())
                        .recordingEventsEnabled(false)
                        .recordChecksum(io.aeron.archive.checksum.Checksums.crc32c())
                        .replayChecksum(io.aeron.archive.checksum.Checksums.crc32c())
                        .threadingMode(ArchiveThreadingMode.SHARED)
                        .replicationChannel(topology.replicationChannel());
        AeronArchive.Context localArchiveClient =
                new AeronArchive.Context()
                        .lock(NoOpLock.INSTANCE)
                        .controlRequestChannel(archiveContext.localControlChannel())
                        .controlResponseChannel(archiveContext.localControlChannel())
                        .aeronDirectoryName(aeronDirectoryName);
        File clusterDirectory = new File(nodeDirectory, "cluster");
        ConsensusModule.Context consensusContext =
                new ConsensusModule.Context()
                        .clusterId(topology.clusterId())
                        .clusterMemberId(topology.nodeId())
                        .clusterMembers(topology.clusterMembers())
                        .clusterDir(clusterDirectory)
                        .ingressChannel(transport.clusterIngressChannel())
                        .replicationChannel(topology.replicationChannel())
                        .maxConcurrentSessions(transport.maxConcurrentSessions())
                        .archiveContext(localArchiveClient.clone())
                        .errorHandler(errorHandler("consensus-module"));
        try (ClusteredMediaDriver ignored =
                ClusteredMediaDriver.launch(
                        mediaDriverContext.terminationHook(barrier::signalAll),
                        archiveContext,
                        consensusContext.terminationHook(barrier::signalAll))) {
            ClusteredServiceContainer.Context serviceContext =
                    new ClusteredServiceContainer.Context()
                            .clusterId(topology.clusterId())
                            .aeronDirectoryName(aeronDirectoryName)
                            .archiveContext(localArchiveClient.clone())
                            .clusterDir(clusterDirectory)
                            .clusteredService(clusteredService)
                            .errorHandler(errorHandler("clustered-service"));
            if (serviceIdleStrategy != null)
                serviceContext.idleStrategySupplier(serviceIdleStrategy);
            try (ClusteredServiceContainer ignoredContainer =
                            ClusteredServiceContainer.launch(
                                    serviceContext.terminationHook(barrier::signalAll));
                    com.surprising.aeron.cluster.CoreDirectQueryServer ignoredDirectQuery =
                            com.surprising.aeron.cluster.CoreDirectQueryServer.start(
                                    topology, clusteredService)) {
                log.info(
                        "Aeron core started productLine={} nodeId={} clusterId={} host={}",
                        topology.productLine(),
                        topology.nodeId(),
                        topology.clusterId(),
                        topology.hostname());
                barrier.await();
            } catch (java.io.IOException io) {
                throw new java.io.UncheckedIOException("Failed to start CoreDirectQueryServer", io);
            }
        }
    }

    public void stop() {
        barrier.signalAll();
    }

    public void destroy() {
        barrier.close();
    }

    private static ErrorHandler errorHandler(String component) {
        return errorHandler(component, status -> Runtime.getRuntime().halt(status));
    }

    static ErrorHandler errorHandler(String component, java.util.function.IntConsumer terminate) {
        return throwable -> {
            if (throwable instanceof AeronException aeronException
                    && aeronException.category() == AeronException.Category.WARN) {
                log.warn("Aeron {} warning", component, aeronException);
                return;
            }
            log.error("Aeron {} failure", component, throwable);
            if (throwable instanceof AeronException aeronException
                            && aeronException.category() == AeronException.Category.FATAL
                    || throwable instanceof org.agrona.concurrent.AgentTerminationException
                    || throwable instanceof Error) {
                terminate.accept(1);
            }
        };
    }

    static long coreClientLivenessTimeoutNs() {
        return TimeUnit.SECONDS.toNanos(30);
    }

    static Supplier<IdleStrategy> serviceIdleStrategySupplier(ServiceIdleStrategy strategy) {
        if (strategy == null) return null;
        return switch (strategy) {
            case BACKOFF -> () -> io.aeron.driver.Configuration.agentIdleStrategy("backoff", null);
            case YIELDING -> YieldingIdleStrategy::new;
        };
    }

    static long corePublicationUnblockTimeoutNs() {
        return TimeUnit.SECONDS.toNanos(60);
    }
}
