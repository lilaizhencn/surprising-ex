package com.surprising.aeron.bootstrap;

import com.surprising.aeron.config.*;
import com.surprising.aeron.controller.AeronTradingClusterService;
import com.surprising.aeron.service.export.CoreProjectionExportConfiguration;
import com.surprising.aeron.support.egress.ClusterServiceEgress;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** 零 Spring/Nacos 依赖的纯 Java 交易 Core 节点启动入口。 */
@Slf4j
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public class SurprisingCoreApplication {
    public static void main(String[] args) {
        long startedAt = System.nanoTime();
        CoreConfigLoader loader = CoreConfigLoader.load(args);
        CoreConfiguration coreConfig = loader.coreConfiguration();
        ClusterTopology clusterTopology = coreConfig.clusterTopology();
        LaneTopology laneTopology = coreConfig.laneTopology();
        TradingCpuAffinity cpuAffinity = coreConfig.tradingCpuAffinity();
        CoreRuntimeConfiguration runtimeConfig = loader.runtimeConfiguration();
        CoreTransportConfiguration transportConfig = loader.transportConfiguration();
        RealtimeConfiguration realtimeConfig = loader.realtimeConfiguration();
        CoreProjectionExportConfiguration exportConfig = loader.exportConfiguration();
        ClusterServiceEgress egress = new ClusterServiceEgress();
        AeronTradingClusterService clusteredService =
                new AeronTradingClusterService(
                        clusterTopology,
                        egress,
                        cpuAffinity,
                        laneTopology,
                        runtimeConfig,
                        realtimeConfig,
                        java.util.List.of(),
                        exportConfig);
        AeronCoreLifecycle lifecycle =
                new AeronCoreLifecycle(clusterTopology, clusteredService, transportConfig);
        Thread shutdownHook = new Thread(lifecycle::stop, "core-shutdown-hook");
        Runtime.getRuntime().addShutdownHook(shutdownHook);
        log.info(
                "Started SurprisingCoreApplication in {} ms (pure Java, zero Spring/Nacos)",
                (System.nanoTime() - startedAt) / 1_000_000L);
        try {
            lifecycle.startAndAwaitShutdown();
        } finally {
            lifecycle.destroy();
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {
            }
        }
    }
}
