package com.surprising.trading.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

import com.surprising.aeron.protocol.CoreOrderStateView;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.*;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.order.config.TradingOrderProperties;
import com.surprising.trading.order.model.GridStrategyModels.CreateGridStrategyRequest;
import com.surprising.trading.trigger.service.TriggerOrderService;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.ObjectMapper;

class ValkeyTradingPersistenceTest {

    @SuppressWarnings("unchecked")
    private static StringRedisTemplate fakeRedis(Map<String, Map<Object, Object>> store) {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redis.opsForHash()).thenReturn(hashOps);
        doAnswer(
                        inv -> {
                            String key = inv.getArgument(0);
                            Object field = inv.getArgument(1);
                            Object value = inv.getArgument(2);
                            store.computeIfAbsent(key, k -> new ConcurrentHashMap<>())
                                    .put(field, value);
                            return null;
                        })
                .when(hashOps)
                .put(any(), any(), any());
        when(hashOps.entries(any()))
                .thenAnswer(
                        inv -> {
                            String key = inv.getArgument(0);
                            return new HashMap<>(store.getOrDefault(key, Map.of()));
                        });
        when(hashOps.delete(any(), any()))
                .thenAnswer(
                        inv -> {
                            String key = inv.getArgument(0);
                            Object field = inv.getArgument(1);
                            Map<Object, Object> m = store.get(key);
                            if (m != null && m.remove(field) != null) {
                                return 1L;
                            }
                            return 0L;
                        });
        return redis;
    }

    @Test
    void bracketDispatcherPersistsHydratesMigratesAndDeletesInValkey() {
        Map<String, Map<Object, Object>> store = new ConcurrentHashMap<>();
        StringRedisTemplate redis = fakeRedis(store);
        var props = new TradingOrderProperties();
        props.setProductLine(ProductLine.LINEAR_PERPETUAL);
        var triggers = mock(TriggerOrderService.class);
        var mapper = new ObjectMapper();

        var dispatcher1 = new BracketOrderDispatcher(triggers, null, null, redis, mapper, props);
        var req =
                new PlaceOrderRequest(
                        5L,
                        "c-1",
                        "604",
                        OrderSide.SELL,
                        OrderType.LIMIT,
                        TimeInForce.GTC,
                        500000L,
                        2L,
                        MarginMode.CROSS,
                        PositionSide.NET,
                        false,
                        false,
                        null,
                        450000L,
                        530000L,
                        TriggerPriceSource.MARK,
                        SelfTradePreventionMode.NONE);
        var resp =
                new OrderResponse(
                        10001L,
                        5L,
                        "c-1",
                        "604",
                        OrderSide.SELL,
                        OrderType.LIMIT,
                        TimeInForce.GTC,
                        500000L,
                        2L,
                        0L,
                        2L,
                        MarginMode.CROSS,
                        PositionSide.NET,
                        0L,
                        0L,
                        false,
                        false,
                        OrderStatus.ACCEPTED,
                        null,
                        Instant.now(),
                        Instant.now());
        dispatcher1.registerBracket(req, resp);

        // Simulate Gateway restart with fresh instance hydrating from Valkey
        var dispatcher2 = new BracketOrderDispatcher(triggers, null, null, redis, mapper, props);
        dispatcher2.hydrateFromValkey();
        var list = dispatcher2.listPendingBrackets(5L, "604");
        assertThat(list).hasSize(1);
        assertThat(list.getFirst().orderId()).isEqualTo(10001L);
        assertThat(list.getFirst().takeProfitPriceTicks()).isEqualTo(450000L);

        // Amend migrates bracket from 10001 -> 10002 in Valkey
        var replacedView =
                new CoreOrderStateView(
                        10002L,
                        ProductLine.LINEAR_PERPETUAL,
                        5L,
                        "604",
                        CoreOrderSide.SELL,
                        505000L,
                        2L,
                        0L,
                        2L,
                        false,
                        CoreMarginMode.CROSS,
                        CorePositionSide.NET,
                        CoreOrderType.LIMIT,
                        CoreTimeInForce.GTC,
                        false,
                        "c-2",
                        UUID.randomUUID(),
                        0L,
                        0L,
                        0L,
                        0L,
                        0L,
                        1L,
                        2L,
                        2L,
                        "OPEN",
                        2L);
        dispatcher2.migrateBracket(10001L, 10002L, replacedView);
        var migrated = dispatcher2.listPendingBrackets(5L, "604");
        assertThat(migrated).hasSize(1);
        assertThat(migrated.getFirst().orderId()).isEqualTo(10002L);

        // Immediate terminal cleanup removes from Valkey
        dispatcher2.onOrderTerminal(10002L);
        assertThat(dispatcher2.listPendingBrackets(5L, "604")).isEmpty();
    }

    @Test
    void gridStrategyServicePersistsAndRestoresAcrossRestartViaValkey() {
        Map<String, Map<Object, Object>> store = new ConcurrentHashMap<>();
        StringRedisTemplate redis = fakeRedis(store);
        var props = new TradingOrderProperties();
        props.setProductLine(ProductLine.LINEAR_PERPETUAL);
        var orderService = mock(OrderService.class);
        var orderQueries = mock(OrderQueryService.class);
        var mapper = new ObjectMapper();
        when(orderService.place(any()))
                .thenAnswer(
                        inv -> {
                            PlaceOrderRequest r = inv.getArgument(0);
                            return new OrderResponse(
                                    Math.abs(r.clientOrderId().hashCode()) + 1L,
                                    r.userId(),
                                    r.clientOrderId(),
                                    r.instrumentId(),
                                    r.side(),
                                    r.orderType(),
                                    r.timeInForce(),
                                    r.priceTicks(),
                                    r.quantitySteps(),
                                    0L,
                                    r.quantitySteps(),
                                    r.marginMode(),
                                    r.positionSide(),
                                    0L,
                                    0L,
                                    false,
                                    false,
                                    OrderStatus.ACCEPTED,
                                    null,
                                    Instant.now(),
                                    Instant.now());
                        });

        var svc1 = new GridStrategyService(orderService, orderQueries, null, redis, mapper, props);
        var created =
                svc1.createAndStartGrid(
                        5L,
                        new CreateGridStrategyRequest(
                                "604", ProductLine.LINEAR_PERPETUAL, 480000L, 496000L, 4, 2000000L, true),
                        488000L);
        svc1.pauseGrid(5L, created.strategyId());

        // Simulate restart
        var svc2 = new GridStrategyService(orderService, orderQueries, null, redis, mapper, props);
        svc2.hydrateFromValkey();
        var restored = svc2.listStrategies(5L);
        assertThat(restored).hasSize(1);
        assertThat(restored.getFirst().strategyId()).isEqualTo(created.strategyId());
        assertThat(restored.getFirst().status()).isEqualTo("PAUSED");

        svc2.stopGrid(5L, created.strategyId());
        svc2.deleteGrid(5L, created.strategyId());
        assertThat(svc2.listStrategies(5L)).isEmpty();
    }

    @Test
    void orderExpirationSchedulerPersistsHydratesAndCleansValkey() {
        Map<String, Map<Object, Object>> store = new ConcurrentHashMap<>();
        StringRedisTemplate redis = fakeRedis(store);
        var props = new TradingOrderProperties();
        props.setProductLine(ProductLine.LINEAR_PERPETUAL);
        var aeron = mock(OrderAeronGateway.class);

        var sched1 = new OrderExpirationScheduler(aeron, redis, props);
        sched1.register(5L, 88801L, 1_000_000L);
        assertThat(sched1.trackedCount()).isEqualTo(1);

        var sched2 = new OrderExpirationScheduler(aeron, redis, props);
        sched2.hydrateFromValkey();
        assertThat(sched2.trackedCount()).isEqualTo(1);

        var canceled = sched2.sweepExpired(2_000_000L);
        assertThat(canceled).containsExactly(88801L);
        assertThat(sched2.trackedCount()).isZero();
        verify(aeron, times(1)).commandOutcome(any(), any(), anyLong(), any());
    }
}
