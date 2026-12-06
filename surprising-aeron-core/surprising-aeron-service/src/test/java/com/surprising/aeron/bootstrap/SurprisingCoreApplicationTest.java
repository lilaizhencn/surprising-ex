package com.surprising.aeron.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;

import com.surprising.aeron.config.*;
import com.surprising.aeron.controller.AeronTradingClusterService;
import com.surprising.aeron.support.egress.ClusterServiceEgress;
import com.surprising.product.api.ProductLine;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** 检查纯 Java 发布入口能够装配所有产品线配置与服务，不启动网络和交易线程。 */
class SurprisingCoreApplicationTest {
    @ParameterizedTest
    @EnumSource(ProductLine.class)
    void assemblesEachProductWithTheActualApplicationEntry(ProductLine product) {
        var loader =
                CoreConfigLoader.load(
                        new String[] {
                            "--surprising.aeron.product-line=" + product.name(),
                            "--surprising.aeron.hostnames=localhost",
                            "--surprising.aeron.account-lanes=4",
                            "--surprising.aeron.cpu-affinity.enabled=false"
                        });
        var coreConfig = loader.coreConfiguration();
        var clusterTopology = coreConfig.clusterTopology();
        var laneTopology = coreConfig.laneTopology();
        var egress = new ClusterServiceEgress();
        var service =
                new AeronTradingClusterService(
                        clusterTopology,
                        egress,
                        coreConfig.tradingCpuAffinity(),
                        laneTopology,
                        loader.runtimeConfiguration(),
                        loader.realtimeConfiguration(),
                        java.util.List.of(),
                        loader.exportConfiguration());
        var lifecycle =
                new AeronCoreLifecycle(clusterTopology, service, loader.transportConfiguration());
        assertThat(clusterTopology.productLine()).isEqualTo(product);
        assertThat(laneTopology.accountLaneCount()).isEqualTo(4);
        assertThat(lifecycle).isNotNull();
        lifecycle.destroy();
    }
}
