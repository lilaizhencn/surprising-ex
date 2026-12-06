package com.surprising.aeron.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.surprising.aeron.controller.AeronTradingClusterService;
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
        assertThat(loader.coreConfiguration().laneTopology())
                .isEqualTo(
                        new LaneTopology(
                                1,
                                1,
                                LaneTopology.DEFAULT_ACCOUNT_LANE_SEED,
                                LaneTopology.DEFAULT_MATCHER_WINDOW_SIZE,
                                LaneTopology.DEFAULT_QUEUE_CAPACITY,
                                LaneTopology.DEFAULT_QUEUE_CAPACITY));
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
                            "--surprising.aeron.account-lanes=8"
                        });
        var coreConfig = loader.coreConfiguration();
        var topology = coreConfig.laneTopology();
        var runtimeConfiguration = loader.runtimeConfiguration();
        assertThat(runtimeConfiguration.matcherGroupSize()).isEqualTo(17);
        assertThat(runtimeConfiguration.laneInitialEntities()).isEqualTo(32);
        assertThat(topology).isEqualTo(new LaneTopology(2, 8, 42, 32, 64, 128));
        var cluster = cluster();
        var egress = new ClusterServiceEgress();
        var service =
                new AeronTradingClusterService(
                        coreConfig.clusterTopology(),
                        egress,
                        coreConfig.tradingCpuAffinity(),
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
                            "--surprising.aeron.matching-engines=4",
                            "--surprising.aeron.account-lanes=16",
                            "--surprising.aeron.account-lane-seed=99"
                        });
        assertThat(loader.coreConfiguration().laneTopology())
                .isEqualTo(new LaneTopology(4, 16, 99, 32, 64, 128));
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
                                .laneTopology())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("accountLaneQueueCapacity");
    }

    /**
     * 每条产品线恢复快照中的分片与路由种子，队列容量取显式部署拓扑，不重新读取节点属性。
     *
     * @param product 本次恢复验证的独立产品线
     */
    @ParameterizedTest
    @EnumSource(ProductLine.class)
    void snapshotRoutingAndDeploymentCapacitiesAreRestoredExplicitly(ProductLine product) {
        // 显式传入的旧节点拓扑，账户与 Matcher 应同时使用它。
        var topology = new LaneTopology(2, 4, 42, 32, 64, 128);
        var deployment = new LaneTopology(4, 8, 99, 64, 128, 256);
        var expected = new LaneTopology(2, 4, 42, 64, 128, 256);
        var configuration = CoreRuntimeConfiguration.standalone();
        // 暂存节点当前属性，确保测试结束后恢复，不影响其他产品线。
        String previous = System.getProperty("surprising.aeron.account-lanes");
        System.setProperty("surprising.aeron.account-lanes", "3");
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
                assertThat(restored.accountBook().topology()).isEqualTo(expected);
                assertThat(restored.stateHash()).isEqualTo(original.stateHash());
                try (var again =
                        com.surprising.aeron.service.snapshot.SectionedCoreSnapshotCodec.decode(
                                restored.snapshot(102), product, configuration, deployment)) {
                    assertThat(again.accountBook().topology()).isEqualTo(expected);
                    assertThat(again.stateHash()).isEqualTo(original.stateHash());
                }
            }
        } finally {
            restoreProperty("surprising.aeron.account-lanes", previous);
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
                    matching-engines: 2
                    account-lanes: 4
                    account-lane-seed: 42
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

    /**
     * 还原本测试临时改动的系统属性。
     *
     * @param key 需要还原的属性名
     * @param previous 测试前原值，空表示原先没有该属性
     */
    private static void restoreProperty(String key, String previous) {
        if (previous == null) System.clearProperty(key);
        else System.setProperty(key, previous);
    }
}
