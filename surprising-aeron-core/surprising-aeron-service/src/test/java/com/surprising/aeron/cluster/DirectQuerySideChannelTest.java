package com.surprising.aeron.cluster;

import static org.assertj.core.api.Assertions.assertThat;

import com.surprising.aeron.client.DirectQueryClient;
import com.surprising.aeron.config.*;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.support.egress.ClusterServiceEgress;
import com.surprising.product.api.ProductLine;
import io.aeron.cluster.service.Cluster;
import io.aeron.logbuffer.Header;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

/** 验证旁路只读查询服务（不写 Raft 日志）、重放进度状态探活、以及重放期间跳过历史只读 QUERY。 */
class DirectQuerySideChannelTest {

    @Test
    void directQueryBypassesRaftLogAndStatusReportsProgress() throws Exception {
        ClusterTopology topology =
                new ClusterTopology(
                        ProductLine.OPTION, 0, List.of("127.0.0.1"), Path.of("target/test-dq"));
        AeronClusterEventHandler handler =
                new AeronClusterEventHandler(
                        topology,
                        new ClusterServiceEgress(),
                        CoreConfiguration.standaloneCapacities(),
                        CoreRuntimeConfiguration.standalone(),
                        RealtimeConfiguration.standalone());
        AtomicReference<Cluster.Role> roleRef = new AtomicReference<>(Cluster.Role.FOLLOWER);
        Cluster cluster =
                (Cluster)
                        Proxy.newProxyInstance(
                                Cluster.class.getClassLoader(),
                                new Class<?>[] {Cluster.class},
                                (proxy, method, args) ->
                                        switch (method.getName()) {
                                            case "role" -> roleRef.get();
                                            case "time" -> 1_700_000_000_000L;
                                            case "logPosition" -> 1024L;
                                            default -> null;
                                        });

        CoreMessage historicalQuery =
                new CoreMessage(
                        CoreMessageHeader.query(
                                CoreMessageType.STATE_HASH_QUERY,
                                UUID.randomUUID(),
                                ProductLine.OPTION,
                                CommandSource.GATEWAY,
                                0,
                                0,
                                0,
                                1_700_000_000_000L,
                                0),
                        CoreMessage.EMPTY_PAYLOAD);
        byte[] encodedHistorical = CoreMessageCodec.encode(historicalQuery);
        Header header = new Header(0, 0);
        header.buffer(new UnsafeBuffer(new byte[64]));

        // 所有 Aeron 回调必须在同一条单线程 Owner 线程执行（与真实 ClusteredServiceAgent 一致）。
        ScheduledExecutorService ownerThread = Executors.newSingleThreadScheduledExecutor();
        try {
            ownerThread
                    .submit(() -> {
                        handler.onStart(cluster, null);
                        // 模拟重放阶段收到历史只读 QUERY（session == null）：应直接跳过，不进入 Owner 队列。
                        handler.onSessionMessage(
                                null,
                                1_700_000_000_000L,
                                new UnsafeBuffer(encodedHistorical),
                                0,
                                encodedHistorical.length,
                                header);
                    })
                    .get(5, TimeUnit.SECONDS);

            assertThat(handler.statusSummary())
                    .contains("role=FOLLOWER")
                    .contains("started=true")
                    .contains("replayedMessages=1");

            // 切换为 LEADER 后，通过旁路 TCP 通道直接执行 STATE_HASH_QUERY，全程不经过 Raft。
            ownerThread
                    .submit(() -> {
                        roleRef.set(Cluster.Role.LEADER);
                        handler.onRoleChange(Cluster.Role.LEADER);
                    })
                    .get(5, TimeUnit.SECONDS);

            try (CoreDirectQueryServer ignored = CoreDirectQueryServer.start(topology, handler);
                    DirectQueryClient client =
                            new DirectQueryClient(
                                    ProductLine.OPTION,
                                    List.of("127.0.0.1"),
                                    Duration.ofSeconds(5))) {
                ScheduledFuture<?> pump =
                        ownerThread.scheduleAtFixedRate(
                                () -> handler.doBackgroundWork(System.nanoTime()),
                                0,
                                1,
                                TimeUnit.MILLISECONDS);
                try {
                    assertThat(client.probeStatus())
                            .contains("role=LEADER")
                            .contains("started=true");
                    CoreResponse response = client.query(historicalQuery);
                    assertThat(response.status()).isEqualTo(ResponseStatus.OK);
                    assertThat(CoreStateQueryCodec.decodeStateHash(response.data())).isNotZero();
                } finally {
                    pump.cancel(false);
                }
            }
        } finally {
            ownerThread.submit(() -> handler.onTerminate(cluster)).get(5, TimeUnit.SECONDS);
            ownerThread.shutdownNow();
        }
    }
}
