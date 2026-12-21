package com.surprising.aeron.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.surprising.aeron.cluster.AeronClusterEventHandler;
import com.surprising.aeron.service.core.TradingCore;
import com.surprising.aeron.support.egress.ClusterServiceEgress;
import com.surprising.product.api.ProductLine;
import io.aeron.cluster.service.Cluster;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import org.agrona.concurrent.NoOpIdleStrategy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** 验证真实配置绑定、纯 Java Loader 到 Owner 的拓扑传递，以及六产品线恢复不读取新的节点路由。 */
class CoreConfigurationTest {
    /** 本测试创建的 YAML 目录，测试结束后由 JUnit 清理。 */
    @TempDir Path directory;

    /** 发布的 YAML 默认采用实测最优的 1M/1L 单线程内联拓扑。 */
    @Test
    void applicationYamlAndJavaDefaultsDescribeTheSameTopology() {
        var loader =
                CoreConfigLoader.load(
                        new String[] {
                            "--surprising.aeron.product-line=SPOT",
                            "--surprising.aeron.hostnames=localhost"
                        });
        assertThat(loader.coreConfiguration().coreCapacities())
                .isEqualTo(
                        new CoreCapacities(
                                CoreCapacities.DEFAULT_MATCHER_WINDOW_SIZE,
                                CoreCapacities.DEFAULT_QUEUE_CAPACITY,
                                CoreCapacities.DEFAULT_QUEUE_CAPACITY));
    }

    /** 命令行覆盖 YAML，真实 Owner 的账户、Matcher 及快照应共用绑定后的拓扑。 */
    @Test
    void springOwnerUsesYamlAndCommandLineWithoutRereadingSystemProperties() throws Exception {
        Path yaml = writeYaml();
        var loader =
                CoreConfigLoader.load(
                        new String[] {
                            "--spring.config.location=" + yaml.toUri(),
                            "--surprising.aeron.product-line=SPOT",
                            "--surprising.aeron.hostnames=localhost",
                            "--surprising.aeron.matcher-window-size=32"
                        });
        var coreConfig = loader.coreConfiguration();
        var topology = coreConfig.coreCapacities();
        var runtimeConfiguration = loader.runtimeConfiguration();
        assertThat(runtimeConfiguration.matcherGroupSize()).isEqualTo(17);
        assertThat(runtimeConfiguration.laneInitialEntities()).isEqualTo(32);
        assertThat(topology).isEqualTo(new CoreCapacities(32, 64, 128));
        var cluster = cluster();
        var egress = new ClusterServiceEgress();
        var service =
                new AeronClusterEventHandler(
                        coreConfig.clusterTopology(),
                        egress,
                        topology,
                        runtimeConfiguration,
                        loader.realtimeConfiguration());
        egress.start(cluster);
        try {
            service.onStart(cluster, null);
            try (var restored =
                    com.surprising.aeron.service.snapshot.SectionedCoreSnapshotCodec.decodePassive(
                            service.captureSnapshot(1, 0),
                            ProductLine.SPOT,
                            runtimeConfiguration,
                            topology)) {
                assertThat(restored.accountBook().topology()).isEqualTo(topology);
            }
        } finally {
            service.onTerminate(cluster);
            egress.clear();
        }
    }

    /** 覆盖配置与命令行共用同一套键归一化规则。 */
    @Test
    void environmentAndCommandLineUseTheSameBindingAsYaml() throws Exception {
        var loader =
                CoreConfigLoader.load(
                        new String[] {
                            "--spring.config.location=" + writeYaml().toUri(),
                            "--surprising.aeron.product-line=SPOT",
                            "--surprising.aeron.hostnames=localhost",
                            "--surprising.aeron.matcher-window-size=128"
                        });
        assertThat(loader.coreConfiguration().coreCapacities())
                .isEqualTo(new CoreCapacities(128, 64, 128));
    }

    /** 非二次幂队列容量必须在创建启动拓扑时拒绝，不能延迟到交易线程执行。 */
    @Test
    void invalidYamlCapacityFailsBeforeOwnerStarts() throws Exception {
        Path yaml = writeYaml();
        assertThatThrownBy(() ->
                        CoreConfigLoader.load(
                                        new String[] {
                                            "--spring.config.location=" + yaml.toUri(),
                                            "--surprising.aeron.product-line=SPOT",
                                            "--surprising.aeron.hostnames=localhost",
                                            "--surprising.aeron.account-lane-queue-capacity=3"
                                        })
                                .coreConfiguration()
                                .coreCapacities())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("accountLaneQueueCapacity");
    }

    /**
     * 六条产品线恢复单分区快照时使用部署节点的队列容量，业务哈希保持不变。
     *
     * @param product 本次恢复验证的独立产品线
     */
    @ParameterizedTest
    @EnumSource(ProductLine.class)
    void snapshotRoutingAndDeploymentCapacitiesAreRestoredExplicitly(ProductLine product) {
        // 显式传入的旧节点拓扑，账户与 Matcher 应同时使用它。
        var topology = new CoreCapacities(32, 64, 128);
        var deployment = new CoreCapacities(64, 128, 256);
        var configuration = CoreRuntimeConfiguration.standalone();
        try (/* 首次启动显式拓扑的独立运行时。 */ var original = new TradingCore(product, topology)) {
            assertThat(original.accountBook().topology()).isSameAs(topology);
            // 捕获真实 Matcher 与账户的配对快照，随后按该快照恢复。
            com.surprising.aeron.service.order.CoreTestCompletion.applyAsynchronously(
                    original,
                    new com.surprising.aeron.protocol.CoreMessage(
                            com.surprising.aeron.protocol.CoreMessageHeader.command(
                                    com.surprising.aeron.protocol.CoreMessageType.ADJUST_BALANCE,
                                    new java.util.UUID(1, 1),
                                    product,
                                    com.surprising.aeron.protocol.CoreProtocolModels.CommandSource
                                            .OPERATIONS,
                                    1,
                                    1,
                                    7,
                                    1,
                                    1),
                            com.surprising.aeron.protocol.TradingCommandCodec
                                    .encodeBalanceAdjustment(
                                            new com.surprising.aeron.protocol.CoreProtocolModels
                                                    .BalanceAdjustmentCommand("USDT", 100))));
            byte[] snapshot = original.snapshot(101);
            try (
            /* 从快照恢复的独立运行时，不读取当前节点路由属性。 */
            var restored =
                    com.surprising.aeron.service.snapshot.SectionedCoreSnapshotCodec.decode(
                            snapshot, product, configuration, deployment)) {
                assertThat(restored.accountBook().topology()).isEqualTo(deployment);
                assertThat(restored.stateHash()).isEqualTo(original.stateHash());
                try (var again =
                        com.surprising.aeron.service.snapshot.SectionedCoreSnapshotCodec.decode(
                                restored.snapshot(102), product, configuration, deployment)) {
                    assertThat(again.accountBook().topology()).isEqualTo(deployment);
                    assertThat(again.stateHash()).isEqualTo(original.stateHash());
                }
            }
        }
    }

    /**
     * 写入非默认节点拓扑，供真实 Spring 配置加载测试使用。
     *
     * @return 当前测试临时目录中的 YAML 路径
     */
    private Path writeYaml() throws Exception {
        return Files.writeString(
                directory.resolve("application.yml"),
                """
                surprising:
                  aeron:
                    matcher-window-size: 32
                    matching-completion-capacity: 64
                    account-lane-queue-capacity: 128
                    matcher-group-size: 17
                    lane-initial-entities: 32
                """);
    }

    /** 创建仅提供 Owner 启动与快照所需元数据的 Cluster 替身。 */
    private static Cluster cluster() {
        return (Cluster)
                Proxy.newProxyInstance(
                        Cluster.class.getClassLoader(),
                        new Class<?>[] {Cluster.class},
                        (/* 当前 Cluster 代理实例，测试不读取。 */ proxy,
                                /* 要查询的 Cluster 方法。 */ method,
                                /* 当前查询的参数，元数据接口不使用。 */ args) ->
                                switch (method.getName()) {
                                    case "role" -> Cluster.Role.LEADER;
                                    case "memberId" -> 0;
                                    case "time", "logPosition" -> 0L;
                                    case "idleStrategy" -> NoOpIdleStrategy.INSTANCE;
                                    default ->
                                            throw new AssertionError(
                                                    "unexpected Cluster API " + method.getName());
                                });
    }
}
