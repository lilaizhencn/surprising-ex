package com.surprising.realtime.provider;

import static org.assertj.core.api.Assertions.*;

import com.surprising.aeron.client.AeronRealtimeReceiver;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import com.surprising.realtime.api.*;
import com.surprising.realtime.provider.config.RealtimeRouterProperties;
import io.aeron.*;
import io.aeron.driver.MediaDriver;
import java.net.ServerSocket;
import java.nio.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/** Real Aeron UDP and Redis-compatible Lua, including loss and node retirement. */
class RealtimeRouterIntegrationTest {
    @TempDir Path temporary;

    @Test
    void targetsOnlySubscribersAndHealsACommitGapWithAnAuthoritativeSnapshot() throws Exception {
        int port = port();
        Process server =
                new ProcessBuilder(
                                System.getProperty("realtime.test.server", "redis-server"),
                                "--bind",
                                "127.0.0.1",
                                "--port",
                                Integer.toString(port),
                                "--save",
                                "",
                                "--appendonly",
                                "no")
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
        var factory =
                new LettuceConnectionFactory(
                        new org.springframework.data.redis.connection.RedisStandaloneConfiguration(
                                "127.0.0.1", port),
                        org.springframework.data.redis.connection.lettuce
                                .LettucePoolingClientConfiguration.builder()
                                .build());
        factory.afterPropertiesSet();
        factory.start();
        try {
            var redis = new StringRedisTemplate(factory);
            await(() -> {
                try (var connection = factory.getConnection()) {
                    return connection.ping() != null;
                } catch (RuntimeException e) {
                    return false;
                }
            });
            String directory = temporary.resolve("aeron").toString();
            String endpointA = "aeron:udp?endpoint=127.0.0.1:" + port(),
                    endpointB = "aeron:udp?endpoint=127.0.0.1:" + port();
            var receivedA = new LinkedBlockingQueue<RealtimeFrame>();
            var receivedB = new LinkedBlockingQueue<RealtimeFrame>();
            var control = new LinkedBlockingQueue<RealtimeFrame>();
            var followerControl = new LinkedBlockingQueue<RealtimeFrame>();
            String leaderEndpoint = "aeron:udp?endpoint=127.0.0.1:" + port(),
                    followerEndpoint = "aeron:udp?endpoint=127.0.0.1:" + port();
            try (var driver =
                            MediaDriver.launch(
                                    new MediaDriver.Context()
                                            .aeronDirectoryName(directory)
                                            .timerIntervalNs(TimeUnit.MILLISECONDS.toNanos(1500))
                                            .dirDeleteOnStart(true)
                                            .dirDeleteOnShutdown(true));
                    var a = new AeronRealtimeReceiver(directory, endpointA, 2103, receivedA::add);
                    var b = new AeronRealtimeReceiver(directory, endpointB, 2103, receivedB::add);
                    var requests =
                            new AeronRealtimeReceiver(
                                    directory, leaderEndpoint, 2102, control::add);
                    var follower =
                            new AeronRealtimeReceiver(
                                    directory, followerEndpoint, 2102, followerControl::add);
                    var router =
                            new RealtimeRouter(
                                    new RealtimeRouterProperties(
                                            directory,
                                            "aeron:ipc",
                                            2101,
                                            2103,
                                            Map.of(
                                                    ProductLine.SPOT,
                                                    "aeron:udp?control-mode=manual"),
                                            Map.of(
                                                    ProductLine.SPOT,
                                                    List.of(leaderEndpoint, followerEndpoint))),
                                    redis);
                    var aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(directory));
                    var publication = aeron.addExclusivePublication("aeron:ipc", 2101)) {
                await(() ->
                        a.ready() && b.ready() && requests.ready() && publication.isConnected());
                var routes = new ValkeyRouteDirectory(redis);
                var views = new ValkeyReadViewStore(redis);
                String nodeA = UUID.randomUUID().toString(), nodeB = UUID.randomUUID().toString();
                routes.heartbeat(nodeA, endpointA, Duration.ofSeconds(30));
                routes.heartbeat(nodeB, endpointB, Duration.ofSeconds(30));
                var userRoute = new RealtimeRoute(ProductLine.SPOT, 42, "USER", "");
                routes.register(userRoute, nodeA, System.currentTimeMillis() + 30000);
                routes.register(
                        new RealtimeRoute(ProductLine.SPOT, 43, "USER", ""),
                        nodeB,
                        System.currentTimeMillis() + 30000);
                var publicRoute = new RealtimeRoute(ProductLine.SPOT, 0, "MARK", "1");
                routes.register(publicRoute, nodeA, System.currentTimeMillis() + 30000);
                routes.register(publicRoute, nodeB, System.currentTimeMillis() + 30000);
                // Exactly one update: a cold UDP publication must retain it until connected.
                offer(
                        publication,
                        frame(RealtimeFrame.Kind.MARK, 0, 1, 0, 0, "1", "", new byte[] {'{', '}'}));
                await(() -> !receivedA.isEmpty() && !receivedB.isEmpty());
                assertThat(router.dropped()).isZero();
                receivedA.clear();
                receivedB.clear();
                // A burst spans several 256-frame drains. Every event remains ordered and
                // reaches only its subscribed node; pipelining must not coalesce trade-like events.
                for (int i = 0; i < 20; i++)
                    routes.register(
                            new RealtimeRoute(
                                    ProductLine.SPOT, 0, "MARK", Integer.toString(10000 + i)),
                            i % 2 == 0 ? nodeA : nodeB,
                            System.currentTimeMillis() + 30000);
                long burstDrops = router.dropped();
                for (int i = 0; i < 1024; i++)
                    assertThat(
                                    router.offer(
                                            frame(
                                                    RealtimeFrame.Kind.MARK,
                                                    0,
                                                    1000 + i,
                                                    0,
                                                    0,
                                                    Integer.toString(10000 + i % 20),
                                                    "",
                                                    new byte[] {'{', '}'})))
                            .isTrue();
                await(() ->
                        receivedA.stream().filter(f -> f.sequence() >= 1000).count() == 512
                                && receivedB.stream().filter(f -> f.sequence() >= 1000).count()
                                        == 512);
                var burstA = receivedA.stream().filter(f -> f.sequence() >= 1000).toList();
                var burstB = receivedB.stream().filter(f -> f.sequence() >= 1000).toList();
                assertThat(burstA).allMatch(f -> Integer.parseInt(f.instrumentId()) % 2 == 0);
                assertThat(burstB).allMatch(f -> Integer.parseInt(f.instrumentId()) % 2 == 1);
                assertThat(burstA.stream().map(RealtimeFrame::sequence).toList())
                        .isSorted()
                        .doesNotHaveDuplicates();
                assertThat(burstB.stream().map(RealtimeFrame::sequence).toList())
                        .isSorted()
                        .doesNotHaveDuplicates();
                assertThat(router.dropped()).isEqualTo(burstDrops);
                receivedA.clear();
                receivedB.clear();
                long droppedBefore = router.dropped();
                assertThat(
                                router.offer(
                                        frame(
                                                RealtimeFrame.Kind.CANDLE,
                                                0,
                                                9,
                                                0,
                                                0,
                                                "1",
                                                "1m",
                                                new byte[17 * 1024 * 1024])))
                        .isFalse();
                assertThat(router.dropped()).isEqualTo(droppedBefore + 1);
                // Candle aggregation is in this process: feed the same bounded queue directly.
                routes.register(
                        new RealtimeRoute(ProductLine.SPOT, 0, "CANDLE", "1"),
                        nodeA,
                        System.currentTimeMillis() + 30000);
                assertThat(
                                router.offer(
                                        frame(
                                                RealtimeFrame.Kind.CANDLE,
                                                0,
                                                10,
                                                0,
                                                0,
                                                "1",
                                                "1m",
                                                new byte[] {'{', '}'})))
                        .isTrue();
                await(() ->
                        receivedA.stream().anyMatch(f -> f.kind() == RealtimeFrame.Kind.CANDLE));
                assertThat(receivedB).noneMatch(f -> f.kind() == RealtimeFrame.Kind.CANDLE);
                receivedA.clear();
                receivedB.clear();
                commit(publication, 100, 0, 1, 7);
                await(() -> receivedA.stream().anyMatch(f -> f.userId() == 42));
                assertThat(receivedB).noneMatch(f -> f.userId() == 42);
                new ValkeySnapshotRequests(redis)
                        .renew(ProductLine.SPOT, 42, System.currentTimeMillis() + 30000);
                RealtimeFrame request = control.poll(10, TimeUnit.SECONDS);
                assertThat(request).isNotNull();
                assertThat(followerControl.poll(5, TimeUnit.SECONDS).snapshotId())
                        .isEqualTo(request.snapshotId());
                snapshot(publication, request.snapshotId(), 100, 1, 7);
                await(() -> views.read(ProductLine.SPOT, 42).status().equals("READY"));
                // An absent callback (export 1 -> 2) must invalidate a previously READY user view.
                commit(publication, 300, 2, 3, 9);
                await(() -> views.read(ProductLine.SPOT, 42).status().equals("STALE"));
                RealtimeFrame replacement = control.poll(10, TimeUnit.SECONDS);
                assertThat(replacement).isNotNull();
                snapshot(publication, replacement.snapshotId(), 300, 3, 9);
                await(() -> views.read(ProductLine.SPOT, 42).status().equals("READY"));
                assertThat(
                                UserReadView.from(views.read(ProductLine.SPOT, 42))
                                        .account()
                                        .balances()
                                        .getFirst()
                                        .availableUnits())
                        .isEqualTo(9);
                receivedA.clear();
                for (int i = 0; i < 1024; i++) commit(publication, 1000 + i, 3 + i, 4 + i, 20 + i);
                await(() ->
                        receivedA.stream()
                                        .filter(f -> f.userId() == 42 && f.sequence() >= 1000)
                                        .count()
                                == 1024);
                assertThat(
                                receivedA.stream()
                                        .filter(f -> f.userId() == 42 && f.sequence() >= 1000)
                                        .map(RealtimeFrame::sequence)
                                        .toList())
                        .isSorted()
                        .doesNotHaveDuplicates();
                assertThat(
                                UserReadView.from(views.read(ProductLine.SPOT, 42))
                                        .account()
                                        .balances()
                                        .getFirst()
                                        .availableUnits())
                        .isEqualTo(1043);
                routes.unregister(userRoute, nodeA);
                receivedA.clear();
                commit(publication, 5000, 1027, 1028, 11);
                Thread.sleep(250);
                assertThat(receivedA).noneMatch(f -> f.sequence() == 5000 && f.userId() == 42);
                assertThat(receivedB).noneMatch(f -> f.userId() == 42);
                // REST demand must be served even without any WebSocket subscriber.
                var market = new ValkeyMarketData(redis);
                offer(
                        publication,
                        frame(RealtimeFrame.Kind.COMMIT_BEGIN, 0, 6000, 0, 0, "", "", new byte[0]));
                offer(
                        publication,
                        frame(
                                RealtimeFrame.Kind.BOOK,
                                0,
                                6000,
                                1,
                                0,
                                "7",
                                "7",
                                CoreStateQueryCodec.encodeOrderBookView(
                                        new CoreOrderBookView(
                                                6000,
                                                List.of(
                                                        new CoreBookLevelView(
                                                                "7",
                                                                CoreOrderSide.BUY,
                                                                99,
                                                                12,
                                                                2))))));
                Thread.sleep(100);
                assertThatThrownBy(() -> market.requireBook(ProductLine.SPOT, "7"))
                        .hasMessageContaining("MARKET_BOOK_UNAVAILABLE");
                offer(
                        publication,
                        frame(RealtimeFrame.Kind.COMMIT_END, 0, 6000, 2, 0, "", "", new byte[0]));
                await(() -> {
                    try {
                        return market.requireBook(ProductLine.SPOT, "7").view().exportSequence()
                                == 6000;
                    } catch (
                            com.surprising.realtime.api.exception.ReadViewUnavailableException
                                    pending) {
                        return false;
                    }
                });
                assertThat(
                                market.requireBook(ProductLine.SPOT, "7")
                                        .view()
                                        .levels()
                                        .getFirst()
                                        .quantitySteps())
                        .isEqualTo(12);
                // Discard only this REST test's demand before checking the 20-instrument sweep.
                redis.opsForZSet().remove("rt:books:SPOT", "7");
                control.clear();
                var bookRequests = new ValkeySnapshotRequests(redis);
                for (int i = 0; i < 20; i++)
                    bookRequests.renewBook(
                            ProductLine.SPOT,
                            Integer.toString(10000 + i),
                            System.currentTimeMillis() + 30000);
                await(() ->
                        control.stream()
                                        .filter(f -> f.kind() == RealtimeFrame.Kind.BOOK_REQUEST)
                                        .map(RealtimeFrame::instrumentId)
                                        .distinct()
                                        .count()
                                == 20);
                assertThat(
                                control.stream()
                                        .filter(f -> f.kind() == RealtimeFrame.Kind.BOOK_REQUEST))
                        .allMatch(f -> f.productLine() == ProductLine.SPOT && f.userId() == 0);
                // No duplicate query for a instrumentId while its first answer is outstanding.
                Thread.sleep(400);
                assertThat(
                                control.stream()
                                        .filter(f -> f.kind() == RealtimeFrame.Kind.BOOK_REQUEST)
                                        .map(RealtimeFrame::instrumentId)
                                        .toList())
                        .hasSize(20)
                        .doesNotHaveDuplicates();
                assertThat(router.failures()).isZero();
                // The optional router control client must never invoke Aeron's process-exit
                // handler when its MediaDriver disappears.
                String previousEpoch = redis.opsForValue().get("rt:source:SPOT");
                publication.close();
                aeron.close();
                driver.close();
                await(() -> router.failures() > 0);
                try (var restarted =
                                MediaDriver.launch(
                                        new MediaDriver.Context()
                                                .aeronDirectoryName(directory)
                                                .dirDeleteOnStart(true)
                                                .dirDeleteOnShutdown(true));
                        var reconnected =
                                Aeron.connect(new Aeron.Context().aeronDirectoryName(directory));
                        var nextPublication =
                                reconnected.addExclusivePublication("aeron:ipc", 2101)) {
                    await(nextPublication::isConnected);
                    // A restarted router control connection resets its source epoch before
                    // using any previously materialized view.
                    await(() -> requests.ready() && follower.ready());
                    await(() ->
                            !Objects.equals(
                                    previousEpoch, redis.opsForValue().get("rt:source:SPOT")));
                }
            }
        } finally {
            factory.destroy();
            server.destroy();
            server.waitFor(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void retriesInOrderWithoutBlockingHealthyNodesAndExpiresDisconnectedQueues() throws Exception {
        int redisPort = port();
        Process server =
                new ProcessBuilder(
                                System.getProperty("realtime.test.server", "redis-server"),
                                "--bind",
                                "127.0.0.1",
                                "--port",
                                Integer.toString(redisPort),
                                "--save",
                                "",
                                "--appendonly",
                                "no")
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
        var factory =
                new LettuceConnectionFactory(
                        new org.springframework.data.redis.connection.RedisStandaloneConfiguration(
                                "127.0.0.1", redisPort),
                        org.springframework.data.redis.connection.lettuce
                                .LettucePoolingClientConfiguration.builder()
                                .build());
        factory.afterPropertiesSet();
        factory.start();
        try {
            var redis = new StringRedisTemplate(factory);
            await(() -> {
                try (var connection = factory.getConnection()) {
                    return connection.ping() != null;
                } catch (RuntimeException ignored) {
                    return false;
                }
            });
            String directory = temporary.resolve("retry-aeron").toString();
            String healthyEndpoint = "aeron:udp?endpoint=127.0.0.1:" + port();
            String delayedEndpoint = "aeron:udp?endpoint=127.0.0.1:" + port();
            String deadEndpoint = "aeron:udp?endpoint=127.0.0.1:" + port();
            var received = new LinkedBlockingQueue<RealtimeFrame>();
            var delayed = new LinkedBlockingQueue<RealtimeFrame>();
            var metrics = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
            try (var driver =
                            MediaDriver.launch(
                                    new MediaDriver.Context()
                                            .aeronDirectoryName(directory)
                                            .dirDeleteOnStart(true)
                                            .dirDeleteOnShutdown(true));
                    var healthy =
                            new AeronRealtimeReceiver(
                                    directory, healthyEndpoint, 2103, received::add);
                    var router =
                            new RealtimeRouter(
                                    new RealtimeRouterProperties(
                                            directory, "aeron:ipc", 2101, 2103, Map.of()),
                                    redis,
                                    metrics)) {
                await(healthy::ready);
                var routes = new ValkeyRouteDirectory(redis);
                var route = new RealtimeRoute(ProductLine.SPOT, 0, "MARK", "1");
                for (var node :
                        Map.of(
                                        "healthy",
                                        healthyEndpoint,
                                        "delayed",
                                        delayedEndpoint,
                                        "dead",
                                        deadEndpoint)
                                .entrySet()) {
                    String nodeId = UUID.randomUUID().toString();
                    routes.heartbeat(nodeId, node.getValue(), Duration.ofSeconds(30));
                    routes.register(route, nodeId, System.currentTimeMillis() + 30000);
                }
                for (int i = 1; i <= 3; i++)
                    assertThat(
                                    router.offer(
                                            frame(
                                                    RealtimeFrame.Kind.MARK,
                                                    0,
                                                    i,
                                                    0,
                                                    0,
                                                    "1",
                                                    "",
                                                    new byte[] {'{', '}'})))
                            .isTrue();
                await(() -> received.size() == 3);
                assertThat(received.stream().map(RealtimeFrame::sequence).toList())
                        .containsExactly(1L, 2L, 3L);
                assertThat(router.dropped()).isZero();
                assertThat(metrics.get("realtime.router.transport.pending.frames").gauge().value())
                        .isEqualTo(6);
                try (var late =
                        new AeronRealtimeReceiver(directory, delayedEndpoint, 2103, delayed::add)) {
                    await(() -> delayed.size() == 3);
                    assertThat(delayed.stream().map(RealtimeFrame::sequence).toList())
                            .containsExactly(1L, 2L, 3L);
                    await(() ->
                            metrics.get("realtime.router.transport.pending.frames").gauge().value()
                                    == 0);
                    assertThat(
                                    metrics.get("realtime.router.transport.pending.bytes")
                                            .gauge()
                                            .value())
                            .isZero();
                    assertThat(metrics.get("realtime.router.transport.expired").gauge().value())
                            .isEqualTo(3);
                    assertThat(router.dropped()).isEqualTo(3);
                    assertThat(router.failures()).isZero();
                    // Shutdown must release a new disconnected queue as well.
                    assertThat(
                                    router.offer(
                                            frame(
                                                    RealtimeFrame.Kind.MARK,
                                                    0,
                                                    4,
                                                    0,
                                                    0,
                                                    "1",
                                                    "",
                                                    new byte[] {'{', '}'})))
                            .isTrue();
                    await(() ->
                            received.size() == 4
                                    && delayed.size() == 4
                                    && metrics.get("realtime.router.transport.pending.frames")
                                                    .gauge()
                                                    .value()
                                            == 1);
                }
                router.close();
                assertThat(metrics.get("realtime.router.transport.pending.frames").gauge().value())
                        .isZero();
                assertThat(metrics.get("realtime.router.transport.pending.bytes").gauge().value())
                        .isZero();
            } finally {
                metrics.close();
            }
        } finally {
            factory.destroy();
            server.destroy();
            server.waitFor(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void badFrameInvalidatesAReadySourceEvenWhenNoLaterCommitArrives() throws Exception {
        int port = port();
        Process server =
                new ProcessBuilder(
                                System.getProperty("realtime.test.server", "redis-server"),
                                "--bind",
                                "127.0.0.1",
                                "--port",
                                Integer.toString(port),
                                "--save",
                                "",
                                "--appendonly",
                                "no")
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
        var factory =
                new LettuceConnectionFactory(
                        new org.springframework.data.redis.connection.RedisStandaloneConfiguration(
                                "127.0.0.1", port));
        factory.afterPropertiesSet();
        factory.start();
        try {
            var redis = new StringRedisTemplate(factory);
            await(() -> {
                try (var connection = factory.getConnection()) {
                    return connection.ping() != null;
                } catch (RuntimeException failure) {
                    return false;
                }
            });
            String directory = temporary.resolve("receiver-recovery").toString();
            try (var driver =
                            MediaDriver.launch(
                                    new MediaDriver.Context()
                                            .aeronDirectoryName(directory)
                                            .dirDeleteOnStart(true)
                                            .dirDeleteOnShutdown(true));
                    var router =
                            new RealtimeRouter(
                                    new RealtimeRouterProperties(
                                            directory,
                                            "aeron:ipc",
                                            2101,
                                            2103,
                                            Map.of(ProductLine.SPOT, "aeron:ipc")),
                                    redis);
                    var aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(directory));
                    var publication = aeron.addExclusivePublication("aeron:ipc", 2101)) {
                await(publication::isConnected);
                await(() -> redis.opsForValue().get("rt:source:SPOT") != null);
                String epoch = redis.opsForValue().get("rt:source:SPOT");
                var views = new ValkeyReadViewStore(redis);
                var snapshot =
                        List.of(
                                frame(
                                        RealtimeFrame.Kind.SNAPSHOT_BEGIN,
                                        42,
                                        100,
                                        0,
                                        1,
                                        "",
                                        "",
                                        new byte[0]),
                                frame(RealtimeFrame.Kind.USER, 42, 100, 1, 1, "", "user", user(7)),
                                frame(
                                        RealtimeFrame.Kind.SNAPSHOT_END,
                                        42,
                                        100,
                                        2,
                                        1,
                                        "",
                                        "",
                                        number(1)));
                assertThat(views.install(snapshot, System.currentTimeMillis(), epoch)).isTrue();
                assertThat(views.read(ProductLine.SPOT, 42).status()).isEqualTo("READY");
                var corrupt = new UnsafeBuffer(new byte[16]);
                await(() -> publication.offer(corrupt) > 0);
                await(() -> !Objects.equals(epoch, redis.opsForValue().get("rt:source:SPOT")));
                assertThat(router.failures()).isPositive();
                assertThat(views.read(ProductLine.SPOT, 42).status()).isNotEqualTo("READY");
            }
        } finally {
            factory.destroy();
            server.destroy();
            server.waitFor(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void receiverInputOverflowInvalidatesOldEpochAndRecoversOnlyFromCompleteBaseline()
            throws Exception {
        int port = port();
        Process server =
                new ProcessBuilder(
                                System.getProperty("realtime.test.server", "redis-server"),
                                "--bind",
                                "127.0.0.1",
                                "--port",
                                Integer.toString(port),
                                "--save",
                                "",
                                "--appendonly",
                                "no")
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
        var factory =
                new LettuceConnectionFactory(
                        new org.springframework.data.redis.connection.RedisStandaloneConfiguration(
                                "127.0.0.1", port));
        factory.afterPropertiesSet();
        factory.start();
        var releaseOwner = new CountDownLatch(1);
        try {
            var redis = org.mockito.Mockito.spy(new StringRedisTemplate(factory));
            await(() -> {
                try (var connection = factory.getConnection()) {
                    return connection.ping() != null;
                } catch (RuntimeException failure) {
                    return false;
                }
            });
            var ownerBlocked = new CountDownLatch(1);
            var blockNextLookup = new java.util.concurrent.atomic.AtomicBoolean(true);
            org.mockito.Mockito.doAnswer(
                            call -> {
                                if (blockNextLookup.compareAndSet(true, false)) {
                                    ownerBlocked.countDown();
                                    assertThat(releaseOwner.await(20, TimeUnit.SECONDS)).isTrue();
                                }
                                return call.callRealMethod();
                            })
                    .when(redis)
                    .executePipelined(
                            org.mockito.ArgumentMatchers
                                    .<org.springframework.data.redis.core.RedisCallback<?>>any());
            String directory = temporary.resolve("input-overflow").toString();
            var control = new LinkedBlockingQueue<RealtimeFrame>();
            try (var driver =
                            MediaDriver.launch(
                                    new MediaDriver.Context()
                                            .aeronDirectoryName(directory)
                                            .dirDeleteOnStart(true)
                                            .dirDeleteOnShutdown(true));
                    var controlReceiver =
                            new AeronRealtimeReceiver(directory, "aeron:ipc", 2102, control::add);
                    var router =
                            new RealtimeRouter(
                                    new RealtimeRouterProperties(
                                            directory,
                                            "aeron:ipc",
                                            2101,
                                            2103,
                                            Map.of(ProductLine.SPOT, "aeron:ipc")),
                                    redis);
                    var aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(directory));
                    var publication = aeron.addExclusivePublication("aeron:ipc", 2101)) {
                await(() -> publication.isConnected() && controlReceiver.ready());
                await(() -> redis.opsForValue().get("rt:source:SPOT") != null);
                String epoch = redis.opsForValue().get("rt:source:SPOT");
                var views = new ValkeyReadViewStore(redis);
                assertThat(
                                views.install(
                                        List.of(
                                                frame(
                                                        RealtimeFrame.Kind.SNAPSHOT_BEGIN,
                                                        42,
                                                        100,
                                                        0,
                                                        1,
                                                        "",
                                                        "",
                                                        new byte[0]),
                                                frame(
                                                        RealtimeFrame.Kind.USER,
                                                        42,
                                                        100,
                                                        1,
                                                        1,
                                                        "",
                                                        "user",
                                                        user(7)),
                                                frame(
                                                        RealtimeFrame.Kind.SNAPSHOT_END,
                                                        42,
                                                        100,
                                                        2,
                                                        1,
                                                        "",
                                                        "",
                                                        number(1))),
                                        System.currentTimeMillis(),
                                        epoch))
                        .isTrue();
                assertThat(views.read(ProductLine.SPOT, 42).status()).isEqualTo("READY");
                offer(
                        publication,
                        frame(RealtimeFrame.Kind.MARK, 0, 1, 0, 0, "1", "", new byte[] {'{', '}'}));
                assertThat(ownerBlocked.await(2, TimeUnit.SECONDS)).isTrue();
                // The owner is deterministically paused: 8192 slots fill before the next frame.
                for (int index = 0; index < 8193; index++)
                    offer(
                            publication,
                            frame(
                                    RealtimeFrame.Kind.MARK,
                                    0,
                                    2 + index,
                                    0,
                                    0,
                                    "1",
                                    "",
                                    new byte[] {'{', '}'}));
                await(() -> router.dropped() > 0 && router.failures() > 0);
                releaseOwner.countDown();
                await(() -> !Objects.equals(epoch, redis.opsForValue().get("rt:source:SPOT")));
                assertThat(views.read(ProductLine.SPOT, 42).status()).isNotEqualTo("READY");
                new ValkeySnapshotRequests(redis)
                        .renew(ProductLine.SPOT, 42, System.currentTimeMillis() + 30000);
                var request = control.poll(10, TimeUnit.SECONDS);
                assertThat(request).isNotNull();
                snapshot(publication, request.snapshotId(), 200, 2, 9);
                await(() -> views.read(ProductLine.SPOT, 42).status().equals("READY"));
                assertThat(views.read(ProductLine.SPOT, 42).snapshotVersion())
                        .isEqualTo(RealtimeVersion.fence(200));
            }
        } finally {
            releaseOwner.countDown();
            factory.destroy();
            server.destroy();
            server.waitFor(5, TimeUnit.SECONDS);
        }
    }

    private static void commit(
            ExclusivePublication p, long position, long previous, long end, long balance)
            throws Exception {
        offer(
                p,
                frame(
                        RealtimeFrame.Kind.COMMIT_BEGIN,
                        0,
                        position,
                        0,
                        0,
                        "",
                        "",
                        number(previous)));
        offer(p, frame(RealtimeFrame.Kind.BALANCE, 42, position, 1, 0, "", "USDT", user(balance)));
        offer(p, frame(RealtimeFrame.Kind.COMMIT_END, 0, position, 2, 0, "", "", number(end)));
    }

    private static void snapshot(
            ExclusivePublication p, long id, long position, long export, long balance)
            throws Exception {
        offer(
                p,
                frame(RealtimeFrame.Kind.SNAPSHOT_BEGIN, 42, position, 0, id, "", "", new byte[0]));
        offer(p, frame(RealtimeFrame.Kind.USER, 42, position, 1, id, "", "user", user(balance)));
        offer(
                p,
                frame(
                        RealtimeFrame.Kind.SNAPSHOT_END,
                        42,
                        position,
                        2,
                        id,
                        "",
                        "",
                        number(export)));
    }

    private static byte[] user(long balance) {
        return CoreStateQueryCodec.encodeUserState(
                new CoreUserStateView(
                        ProductLine.SPOT,
                        42,
                        1,
                        List.of(new CoreBalanceView("USDT", balance, 0)),
                        List.of(),
                        List.of()));
    }

    private static byte[] number(long n) {
        return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(n).array();
    }

    private static RealtimeFrame frame(
            RealtimeFrame.Kind kind,
            long user,
            long seq,
            int ordinal,
            long id,
            String instrumentId,
            String entity,
            byte[] data) {
        return new RealtimeFrame(
                ProductLine.SPOT,
                kind,
                user,
                seq,
                ordinal,
                System.currentTimeMillis(),
                id,
                instrumentId,
                entity,
                data);
    }

    private static void offer(ExclusivePublication p, RealtimeFrame frame) throws Exception {
        var bytes = new UnsafeBuffer(RealtimeFrameCodec.encode(frame));
        await(() -> p.offer(bytes) > 0);
    }

    private static int port() throws Exception {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void await(java.util.function.BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("condition timed out");
            Thread.sleep(10);
        }
    }
}
