package com.surprising.realtime.api;

import static org.assertj.core.api.Assertions.*;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import java.net.ServerSocket;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

class ValkeyReadViewIntegrationTest {
    static Process server;
    static LettuceConnectionFactory factory;
    static StringRedisTemplate redis;
    static ValkeyReadViewStore store;

    @BeforeAll
    static void start() throws Exception {
        int port;
        try (var socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        server =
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
        factory = new LettuceConnectionFactory("127.0.0.1", port);
        factory.afterPropertiesSet();
        factory.start();
        redis = new StringRedisTemplate(factory);
        store = new ValkeyReadViewStore(redis);
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (true) {
            try (var connection = factory.getConnection()) {
                connection.ping();
                break;
            } catch (RuntimeException e) {
                if (System.nanoTime() > deadline) throw e;
                Thread.sleep(20);
            }
        }
    }

    @AfterAll
    static void stop() {
        if (factory != null) factory.destroy();
        if (server != null) server.destroy();
    }

    @BeforeEach
    void clear() {
        try (var connection = factory.getConnection()) {
            connection.serverCommands().flushDb();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(ProductLine.class)
    void publicBooksAreIsolatedExpireAndRejectPreviousRouterEpoch(ProductLine product) {
        long now = System.currentTimeMillis();
        var market = new ValkeyMarketData(redis);
        store.sourceEpoch(product, "current");
        assertThatThrownBy(() -> market.requireBook(product, "1"))
                .isInstanceOf(
                        com.surprising.realtime.api.exception.ReadViewUnavailableException.class)
                .hasMessageContaining("MARKET_BOOK_UNAVAILABLE");
        assertThat(new ValkeySnapshotRequests(redis).books(product, now, 0, 10)).contains("1");
        var frame =
                new RealtimeFrame(
                        product,
                        RealtimeFrame.Kind.BOOK,
                        0,
                        100,
                        1,
                        1234,
                        0,
                        "1",
                        "1",
                        CoreStateQueryCodec.encodeOrderBookView(
                                new CoreOrderBookView(
                                        100,
                                        List.of(
                                                new CoreBookLevelView(
                                                        "1", CoreOrderSide.BUY, 99, 12, 2)))));
        market.install(frame, "current", now);
        var book = market.requireBook(product, "1");
        assertThat(book.view().exportSequence()).isEqualTo(100);
        assertThat(book.refreshedAt()).isEqualTo(now);
        assertThat(market.requireBook(product, "1").refreshedAt()).isEqualTo(now);
        assertThat(book.view().levels().getFirst().quantitySteps()).isEqualTo(12);
        assertThatThrownBy(() -> market.requireBook(product, "2"))
                .hasMessageContaining("MARKET_BOOK_UNAVAILABLE");
        var other = ProductLine.values()[(product.ordinal() + 1) % ProductLine.values().length];
        assertThatThrownBy(() -> market.requireBook(other, "1"))
                .hasMessageContaining("MARKET_BOOK_UNAVAILABLE");
        market.install(frame, "current", now - 5_001);
        assertThatThrownBy(() -> market.requireBook(product, "1"))
                .hasMessageContaining("MARKET_BOOK_UNAVAILABLE");
        market.install(frame, "previous", now);
        assertThatThrownBy(() -> market.requireBook(product, "1"))
                .hasMessageContaining("MARKET_BOOK_UNAVAILABLE");
        // A new router epoch may legitimately restart at a lower sequence; empty replaces old
        // depth.
        var empty =
                new RealtimeFrame(
                        product,
                        RealtimeFrame.Kind.BOOK,
                        0,
                        1,
                        1,
                        2345,
                        0,
                        "1",
                        "1",
                        CoreStateQueryCodec.encodeOrderBookView(
                                new CoreOrderBookView(1, List.of())));
        market.install(empty, "current", System.currentTimeMillis());
        assertThat(market.requireBook(product, "1").view().levels()).isEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(ProductLine.class)
    void pointQueriesReadOnlyTargetEntitiesAndPreserveReadGuards(ProductLine product) {
        long now = System.currentTimeMillis();
        var state =
                new CoreUserStateView(
                        product,
                        42,
                        1,
                        CorePositionMode.ONE_WAY,
                        List.of(new CoreBalanceView("USDT", 10, 2)),
                        List.of(),
                        List.of(
                                new CorePositionView(
                                        "1",
                                        "USDT",
                                        CoreMarginMode.CROSS,
                                        CorePositionSide.NET,
                                        3,
                                        100,
                                        300,
                                        0,
                                        20)));
        var snapshot =
                List.of(
                        new RealtimeFrame(
                                product,
                                RealtimeFrame.Kind.SNAPSHOT_BEGIN,
                                42,
                                100,
                                0,
                                now,
                                1,
                                "",
                                "",
                                new byte[0]),
                        new RealtimeFrame(
                                product,
                                RealtimeFrame.Kind.USER,
                                42,
                                100,
                                1,
                                now,
                                1,
                                "",
                                "user",
                                CoreStateQueryCodec.encodeUserState(state)),
                        new RealtimeFrame(
                                product,
                                RealtimeFrame.Kind.SNAPSHOT_END,
                                42,
                                100,
                                2,
                                now,
                                1,
                                "",
                                "",
                                new byte[0]));
        store.install(snapshot, now);
        // Unrelated entities must never be transported or decoded by a point query.
        String key = "rt:view:{" + product.name() + ":42}";
        redis.opsForHash().put(key, "ORDER:unrelated", "intentionally invalid frame");
        var queries = new ValkeyUserQueries(redis);
        assertThat(queries.balance(product, 42, "USDT", null).orElseThrow().availableUnits())
                .isEqualTo(10);
        assertThat(queries.balance(product, 42, "BTC", null)).isEmpty();
        assertThat(
                        queries.position(
                                        product,
                                        42,
                                        "1",
                                        CoreMarginMode.CROSS,
                                        CorePositionSide.NET,
                                        null)
                                .orElseThrow()
                                .signedQuantitySteps())
                .isEqualTo(3);
        var zero =
                new CoreUserStateView(
                        product,
                        42,
                        2,
                        List.of(new CoreBalanceView("USDT", 0, 0)),
                        List.of(),
                        List.of(
                                new CorePositionView(
                                        "1",
                                        "USDT",
                                        CoreMarginMode.CROSS,
                                        CorePositionSide.NET,
                                        0,
                                        0,
                                        0,
                                        0,
                                        0)));
        store.applyBatch(
                List.of(
                        new RealtimeFrame(
                                product,
                                RealtimeFrame.Kind.BALANCE,
                                42,
                                101,
                                1,
                                now,
                                0,
                                "",
                                "USDT",
                                CoreStateQueryCodec.encodeUserState(zero)),
                        new RealtimeFrame(
                                product,
                                RealtimeFrame.Kind.POSITION,
                                42,
                                101,
                                2,
                                now,
                                0,
                                "1",
                                "1:NET",
                                CoreStateQueryCodec.encodeUserState(zero))),
                7);
        assertThat(queries.balance(product, 42, "USDT", 7L).orElseThrow().availableUnits())
                .isZero();
        assertThat(
                        queries.position(
                                product, 42, "1", CoreMarginMode.CROSS, CorePositionSide.NET, 7L))
                .isEmpty();
        store.install(
                snapshot,
                now); // late baseline cannot resurrect a newer zero balance or closed position
        assertThat(queries.balance(product, 42, "USDT", 7L).orElseThrow().availableUnits())
                .isZero();
        assertThat(
                        queries.position(
                                product, 42, "1", CoreMarginMode.CROSS, CorePositionSide.NET, 7L))
                .isEmpty();
        assertThatThrownBy(() -> queries.balance(product, 42, "USDT", 8L))
                .isInstanceOf(
                        com.surprising.realtime.api.exception.ReadViewUnavailableException.class)
                .hasMessageContaining("READ_VIEW_BEHIND");
        assertThatThrownBy(() -> queries.balance(product, 43, "USDT", null))
                .hasMessageContaining("READ_VIEW_INITIALIZING");
        redis.opsForHash().put(key, "@snapshotAt", Long.toString(now - 20000));
        assertThatThrownBy(() -> queries.balance(product, 42, "USDT", null))
                .hasMessageContaining("READ_VIEW_STALE");
        redis.opsForHash().put(key, "@snapshotAt", Long.toString(now));
        store.sourceEpoch(product, "new-owner");
        assertThatThrownBy(() ->
                        queries.position(
                                product, 42, "1", CoreMarginMode.CROSS, CorePositionSide.NET, null))
                .hasMessageContaining("READ_VIEW_STALE");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(ProductLine.class)
    void orderPointQuerySkipsUnrelatedEntitiesAndRetainsVersionAndIdentityGuards(
            ProductLine product) {
        long now = System.currentTimeMillis();
        var order =
                new CoreOrderStateView(
                        71, product, 42, "1", CoreOrderSide.BUY, 100, 2, 0, 2, false, "OPEN", 1);
        var snapshot =
                List.of(
                        new RealtimeFrame(
                                product,
                                RealtimeFrame.Kind.SNAPSHOT_BEGIN,
                                42,
                                100,
                                0,
                                now,
                                1,
                                "",
                                "",
                                new byte[0]),
                        new RealtimeFrame(
                                product,
                                RealtimeFrame.Kind.USER,
                                42,
                                100,
                                1,
                                now,
                                1,
                                "",
                                "user",
                                CoreStateQueryCodec.encodeUserState(
                                        new CoreUserStateView(
                                                product, 42, 1, List.of(), List.of(), List.of()))),
                        new RealtimeFrame(
                                product,
                                RealtimeFrame.Kind.ORDER,
                                42,
                                100,
                                2,
                                now,
                                1,
                                "1",
                                "71",
                                CoreStateQueryCodec.encodeOrderState(order)),
                        new RealtimeFrame(
                                product,
                                RealtimeFrame.Kind.SNAPSHOT_END,
                                42,
                                100,
                                3,
                                now,
                                1,
                                "",
                                "",
                                new byte[0]));
        store.install(snapshot, now);
        String key = "rt:view:{" + product.name() + ":42}";
        redis.opsForHash().put(key, "ORDER:unrelated", "invalid unrelated frame");
        redis.opsForHash().put(key, "USER:user", "invalid unrelated account baseline");
        var queries = new ValkeyUserQueries(redis);
        assertThat(queries.order(product, 42, 71, null)).isEqualTo(order);
        assertThat(queries.order(product, 42, 72, null)).isNull();
        var closed =
                new CoreOrderStateView(
                        71, product, 42, "1", CoreOrderSide.BUY, 100, 2, 2, 0, false, "FILLED", 2);
        store.applyBatch(
                List.of(
                        new RealtimeFrame(
                                product,
                                RealtimeFrame.Kind.ORDER,
                                42,
                                101,
                                1,
                                now,
                                0,
                                "1",
                                "71",
                                CoreStateQueryCodec.encodeOrderState(closed))),
                7);
        assertThat(queries.order(product, 42, 71, 7L)).isNull();
        store.install(snapshot, now);
        assertThat(queries.order(product, 42, 71, 7L)).isNull();
        assertThatThrownBy(() -> queries.order(product, 42, 71, 8L))
                .hasMessageContaining("READ_VIEW_BEHIND");
        assertThatThrownBy(() -> queries.order(product, 43, 71, null))
                .hasMessageContaining("READ_VIEW_INITIALIZING");
        ProductLine other =
                Arrays.stream(ProductLine.values())
                        .filter(value -> value != product)
                        .findFirst()
                        .orElseThrow();
        assertThatThrownBy(() -> queries.order(other, 42, 71, null))
                .hasMessageContaining("READ_VIEW_INITIALIZING");
        redis.opsForHash().put(key, "@snapshotAt", Long.toString(now - 20000));
        assertThatThrownBy(() -> queries.order(product, 42, 71, null))
                .hasMessageContaining("READ_VIEW_STALE");
        redis.opsForHash().put(key, "@snapshotAt", Long.toString(now));
        store.sourceEpoch(product, "new-owner");
        assertThatThrownBy(() -> queries.order(product, 42, 71, null))
                .hasMessageContaining("READ_VIEW_STALE");
    }

    @Test
    void sourceEpochChangeAndUnavailableSnapshotCannotReturnReady() {
        store.sourceEpoch(ProductLine.SPOT, "first");
        store.install(snapshot(100, 1, 10), 1000, "first");
        assertThat(store.read(ProductLine.SPOT, 42).status()).isEqualTo("READY");
        store.sourceEpoch(ProductLine.SPOT, "second");
        assertThat(store.read(ProductLine.SPOT, 42).status()).isEqualTo("STALE");
        store.install(snapshot(101, 2, 11), 1001, "second");
        assertThat(store.read(ProductLine.SPOT, 42).status()).isEqualTo("READY");
        store.unavailable(ProductLine.SPOT, 42);
        assertThat(store.read(ProductLine.SPOT, 42).status()).isEqualTo("STALE");
    }

    @Test
    void pipelinedRoutesKeepWildcardsPrivateLeasesAndProductBoundaries() {
        var routes = new ValkeyRouteDirectory(redis);
        String exact = UUID.randomUUID().toString(), wildcard = UUID.randomUUID().toString();
        String expired = UUID.randomUUID().toString(), retired = UUID.randomUUID().toString();
        for (String node : List.of(exact, wildcard, expired, retired))
            routes.heartbeat(
                    node, "aeron:udp?endpoint=127.0.0.1:25001", java.time.Duration.ofSeconds(10));
        var btc = new RealtimeRoute(ProductLine.SPOT, 0, "TRADE", "BTCUSDT");
        var eth = new RealtimeRoute(ProductLine.SPOT, 0, "TRADE", "ETHUSDT");
        var perpetual = new RealtimeRoute(ProductLine.LINEAR_PERPETUAL, 0, "TRADE", "BTCUSDT");
        var user = new RealtimeRoute(ProductLine.SPOT, 42, "USER", "");
        routes.register(btc, exact, 2000);
        routes.register(btc, expired, 1000);
        routes.register(btc, retired, 2000);
        routes.register(new RealtimeRoute(ProductLine.SPOT, 0, "TRADE", "*"), wildcard, 2000);
        routes.register(user, exact, 2000);
        routes.removeNode(retired);
        var requested = List.of(btc, eth, perpetual, user);
        var batch = routes.targets(requested, 1000);
        assertThat(batch.get(btc)).containsOnlyKeys(exact, wildcard);
        assertThat(batch.get(eth)).containsOnlyKeys(wildcard);
        assertThat(batch.get(perpetual)).isEmpty();
        assertThat(batch.get(user)).containsOnlyKeys(exact);
        routes.unregister(btc, exact);
        assertThat(routes.targets(requested, 1001).get(btc)).containsOnlyKeys(wildcard);
        assertThat(routes.targets(requested, 2000).values()).allMatch(Map::isEmpty);
        assertThat(routes.targets(List.of(), 1000)).isEmpty();
    }

    @Test
    void delayedMembershipUpdatesCannotResurrectAnUnsubscribedNode() {
        var routes = new ValkeyRouteDirectory(redis);
        String node = UUID.randomUUID().toString();
        var route = new RealtimeRoute(ProductLine.SPOT, 42, "ORDERS", "BTCUSDT");
        assertThat(route)
                .isEqualTo(new RealtimeRoute(ProductLine.SPOT, 42, "POSITIONS", "ETHUSDT"));
        routes.heartbeat(
                node, "aeron:udp?endpoint=127.0.0.1:25001", java.time.Duration.ofSeconds(10));
        routes.membership(route, node, 2000, 1);
        routes.membership(route, node, 0, 3);
        routes.membership(route, node, 2000, 2);
        assertThat(routes.targets(route, 1000)).isEmpty();
    }

    @Test
    void initializationIsExplicitAndDeltasCannotInitializeIncompleteViews() {
        assertThat(store.read(ProductLine.SPOT, 42).status()).isEqualTo("INITIALIZING");
        store.apply(balance(101, 1, 7));
        assertThat(store.read(ProductLine.SPOT, 42).status()).isEqualTo("INITIALIZING");
        store.install(snapshot(100, 9, 5), 1000);
        assertThat(
                        UserReadView.from(store.read(ProductLine.SPOT, 42))
                                .account()
                                .balances()
                                .getFirst()
                                .availableUnits())
                .isEqualTo(7);
        assertThat(store.read(ProductLine.SPOT, 42).status()).isEqualTo("READY");
    }

    @Test
    void pipelinedCommitsPreserveSnapshotFenceVersionsAndExportWatermark() {
        store.install(snapshot(100, 1, 10), 1000);
        store.applyCommits(
                List.of(
                        commit(99, 1, 999),
                        commit(101, 2, 11),
                        commit(102, 3, 12),
                        commit(101, 2, 999)));
        var view = store.read(ProductLine.SPOT, 42);
        assertThat(view.status()).isEqualTo("READY");
        assertThat(UserReadView.from(view).account().balances().getFirst().availableUnits())
                .isEqualTo(12);
        assertThat(redis.opsForHash().get("rt:view:{SPOT:42}", "@exportSequence"))
                .isEqualTo(RealtimeVersion.of(3, 0));
        store.install(snapshot(103, 2, 13), 1002);
        store.applyCommits(List.of(commit(102, 3, 999)));
        assertThat(
                        UserReadView.from(store.read(ProductLine.SPOT, 42))
                                .account()
                                .balances()
                                .getFirst()
                                .availableUnits())
                .isEqualTo(13);
        assertThat(store.read(ProductLine.SPOT, 43).status()).isEqualTo("INITIALIZING");
        assertThat(store.read(ProductLine.LINEAR_PERPETUAL, 42).status()).isEqualTo("INITIALIZING");
    }

    @Test
    void pipelineRestoresFlushedScriptCacheWithoutLosingVersionsOrOtherProducts() {
        store.install(snapshot(100, 1, 10), 1000);
        store.applyCommits(List.of(commit(101, 2, 11)));
        try (var connection = factory.getConnection()) {
            connection.scriptingCommands().scriptFlush();
        }
        store.applyCommits(List.of(commit(102, 3, 12), commit(103, 4, 13), commit(102, 3, 999)));
        var view = store.read(ProductLine.SPOT, 42);
        assertThat(UserReadView.from(view).account().balances().getFirst().availableUnits())
                .isEqualTo(13);
        assertThat(view.exportSequence()).isEqualTo(4);
        assertThat(store.read(ProductLine.SPOT, 43).status()).isEqualTo("INITIALIZING");
        assertThat(store.read(ProductLine.LINEAR_PERPETUAL, 42).status()).isEqualTo("INITIALIZING");
        // The recovered cache supports the next SHA-only pipeline as well.
        store.applyCommits(List.of(commit(104, 5, 14)));
        assertThat(
                        UserReadView.from(store.read(ProductLine.SPOT, 42))
                                .account()
                                .balances()
                                .getFirst()
                                .availableUnits())
                .isEqualTo(14);
    }

    private static List<RealtimeFrame> commit(long sequence, long export, long units) {
        byte[] end =
                java.nio.ByteBuffer.allocate(8)
                        .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        .putLong(export)
                        .array();
        return List.of(
                balance(sequence, 1, units),
                new RealtimeFrame(
                        ProductLine.SPOT,
                        RealtimeFrame.Kind.COMMIT_END,
                        0,
                        sequence,
                        2,
                        1,
                        0,
                        "",
                        "",
                        end));
    }

    @Test
    void preservesVersionsAboveJavaScriptIntegerPrecisionAndPreventsResurrection() {
        long seq = 9_007_199_254_740_992L;
        store.install(snapshot(seq, 1, 10), 1000);
        assertThat(store.apply(balance(seq, 1, 1))).isFalse();
        assertThat(store.apply(balance(seq + 1, 1, 11))).isTrue();
        assertThat(store.apply(balance(seq + 1, 1, 99))).isFalse();
        assertThat(store.apply(balance(seq + 1, 0, 98))).isFalse();
        store.install(snapshot(seq, 2, 3), 1001);
        assertThat(
                        UserReadView.from(store.read(ProductLine.SPOT, 42))
                                .account()
                                .balances()
                                .getFirst()
                                .availableUnits())
                .isEqualTo(11);
        store.install(snapshot(seq + 2, 3, 12), 1003);
        assertThat(store.apply(balance(seq + 1, 3, 0))).isFalse();
        assertThat(
                        UserReadView.from(store.read(ProductLine.SPOT, 42))
                                .account()
                                .balances()
                                .getFirst()
                                .availableUnits())
                .isEqualTo(12);
    }

    @Test
    void rejectsGappedOrMixedSnapshotsAndKeepsProductsAndUsersSeparate() {
        var invalid = new ArrayList<>(snapshot(3, 1, 10));
        invalid.remove(1);
        assertThatThrownBy(() -> store.install(invalid, 1))
                .isInstanceOf(IllegalArgumentException.class);
        store.install(snapshot(3, 1, 10), 1);
        assertThat(store.read(ProductLine.SPOT, 43).status()).isEqualTo("INITIALIZING");
        var other =
                Arrays.stream(ProductLine.values())
                        .filter(p -> p != ProductLine.SPOT)
                        .findFirst()
                        .orElseThrow();
        assertThat(store.read(other, 42).status()).isEqualTo("INITIALIZING");
    }

    @Test
    void routesOnlyToLiveSubscribedNodeAndKeepsOtherProductsPrivate() {
        var routes = new ValkeyRouteDirectory(redis);
        String a = UUID.randomUUID().toString(), b = UUID.randomUUID().toString();
        var route = new RealtimeRoute(ProductLine.SPOT, 42, "USER", "");
        routes.heartbeat(a, "aeron:udp?endpoint=127.0.0.1:25001", java.time.Duration.ofSeconds(10));
        routes.heartbeat(b, "aeron:udp?endpoint=127.0.0.1:25002", java.time.Duration.ofSeconds(10));
        routes.register(route, a, 2000);
        routes.register(new RealtimeRoute(ProductLine.SPOT, 43, "USER", ""), b, 2000);
        assertThat(routes.targets(route, 1000)).containsOnlyKeys(a);
        routes.removeNode(a);
        assertThat(routes.targets(route, 1000)).isEmpty();
    }

    @Test
    void snapshotAssemblerDiscardsPartialBatchesAndExpiresThem() {
        var assembler = new SnapshotAssembler();
        var frames = snapshot(10, 5, 1);
        assertThat(assembler.accept(frames.getFirst(), 0)).isEmpty();
        assertThat(assembler.accept(frames.getLast(), 1)).isEmpty();
        for (int i = 0; i < frames.size() - 1; i++)
            assertThat(assembler.accept(frames.get(i), 2)).isEmpty();
        assertThat(assembler.accept(frames.getLast(), 3)).hasSize(3);
        assembler.accept(frames.getFirst(), 0);
        assertThat(assembler.accept(frames.get(1), 6000)).isEmpty();
    }

    static RealtimeFrame balance(long seq, int ordinal, long units) {
        return new RealtimeFrame(
                ProductLine.SPOT,
                RealtimeFrame.Kind.BALANCE,
                42,
                seq,
                ordinal,
                1,
                0,
                "",
                "USDT",
                user(units));
    }

    static byte[] user(long units) {
        return CoreStateQueryCodec.encodeUserState(
                new CoreUserStateView(
                        ProductLine.SPOT,
                        42,
                        1,
                        List.of(new CoreBalanceView("USDT", units, 0)),
                        List.of(),
                        List.of()));
    }

    static List<RealtimeFrame> snapshot(long seq, long id, long units) {
        return List.of(
                new RealtimeFrame(
                        ProductLine.SPOT,
                        RealtimeFrame.Kind.SNAPSHOT_BEGIN,
                        42,
                        seq,
                        0,
                        1,
                        id,
                        "",
                        "",
                        new byte[0]),
                new RealtimeFrame(
                        ProductLine.SPOT,
                        RealtimeFrame.Kind.USER,
                        42,
                        seq,
                        1,
                        1,
                        id,
                        "",
                        "user",
                        user(units)),
                new RealtimeFrame(
                        ProductLine.SPOT,
                        RealtimeFrame.Kind.SNAPSHOT_END,
                        42,
                        seq,
                        2,
                        1,
                        id,
                        "",
                        "",
                        new byte[0]));
    }
}
