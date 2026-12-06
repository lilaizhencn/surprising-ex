package com.surprising.trading.order.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.*;
import com.surprising.trading.api.model.GatewayTradingModels.*;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.order.config.TradingOrderProperties;
import com.surprising.trading.order.repository.AlgoOrderProjectionRepository;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;

class AlgoOrderCancellationTest {
    @Test
    void linksARetiredChildBeforePlacingTheNextSliceWithoutAnOrdinaryOrderLookup() {
        var fixture = new Fixture(List.of(), 1, 900);
        assertThat(fixture.store.response(fixture.store.get(7, 701)).childOrderCount())
                .isEqualTo(1);
        when(fixture.orders.placeAlgoChild(any()))
                .thenAnswer(call -> {
                    var linked = fixture.store.get(7, 701);
                    assertThat(linked.childOrderIds()).containsExactly(900L);
                    assertThat(linked.pendingClosedChildId()).isZero();
                    assertThat(linked.executedQuantitySteps()).isEqualTo(1);
                    assertThat(linked.revision()).isEqualTo(2);
                    PlaceOrderRequest request = call.getArgument(0);
                    assertThat(request.clientOrderId()).isEqualTo("algo-701-1");
                    assertThat(request.quantitySteps()).isEqualTo(1);
                    fixture.childActive.set(true);
                    var child = mock(OrderResponse.class);
                    when(child.orderId()).thenReturn(901L);
                    when(child.status()).thenReturn(OrderStatus.ACCEPTED);
                    return child;
                });
        fixture.service.executeDue(
                fixture.store.record(fixture.store.get(7, 701)), java.time.Instant.now());
        var current = fixture.store.get(7, 701);
        assertThat(current.childOrderIds()).containsExactly(900L, 901L);
        assertThat(current.pendingClosedChildId()).isZero();
        assertThat(current.executedQuantitySteps()).isEqualTo(1);
        assertThat(fixture.store.response(current).childOrderCount()).isEqualTo(2);
        verify(fixture.gateway, never()).orderStateByClientOrderId(anyLong(), anyString());
    }

    @Test
    void cancellationLinksAPendingRetiredChildAndPreservesItsExecutionProgress() {
        var fixture = new Fixture(List.of(), 1, 900);
        var response = fixture.service.cancel(new CancelAlgoOrderRequest(7, 701));
        assertThat(response.status()).isEqualTo(AlgoOrderStatus.CANCELED);
        assertThat(response.executedQuantitySteps()).isEqualTo(1);
        assertThat(response.childOrderCount()).isEqualTo(1);
        assertThat(fixture.store.get(7, 701).childOrderIds()).containsExactly(900L);
        assertThat(fixture.store.get(7, 701).pendingClosedChildId()).isZero();
        verify(fixture.orders).cancel(new CancelOrderRequest(7, 900));
        verify(fixture.orders, never()).placeAlgoChild(any());
        verify(fixture.gateway, never()).orderStateByClientOrderId(anyLong(), anyString());
    }

    @Test
    void discoversAnOpenChildWhosePlacementReplyWasLostBeforePlacingAnotherSlice() {
        var fixture = new Fixture(List.of(), 0, 0);
        fixture.childActive.set(true);
        var child = mock(CoreOrderStateView.class);
        when(child.userId()).thenReturn(7L);
        when(child.instrumentId()).thenReturn("1");
        when(child.clientOrderId()).thenReturn("algo-701-0");
        when(child.orderId()).thenReturn(900L);
        when(fixture.gateway.orderStateByClientOrderId(7, "algo-701-0")).thenReturn(child);
        fixture.service.executeDue(
                fixture.store.record(fixture.store.get(7, 701)), java.time.Instant.now());
        assertThat(fixture.store.get(7, 701).childOrderIds()).containsExactly(900L);
        assertThat(fixture.store.get(7, 701).activeChildOrderCount()).isEqualTo(1);
        verify(fixture.orders, never()).placeAlgoChild(any());
    }

    @Test
    void elapsedDurationCancelsTheActualChildBeforeTheParentBecomesTerminal() {
        var fixture = new Fixture(List.of(900L), 0, 0);
        fixture.childActive.set(true);
        fixture.service.executeDue(
                fixture.store.record(fixture.store.get(7, 701)),
                java.time.Instant.now().plusSeconds(31));
        assertThat(fixture.store.get(7, 701).statusCode())
                .isEqualTo(AlgoOrderStatus.CANCELED.ordinal());
        assertThat(fixture.store.get(7, 701).rejectReason()).isEqualTo("执行时长已结束");
        assertThat(fixture.childActive).isFalse();
        verify(fixture.orders).cancel(new CancelOrderRequest(7, 900));
        verify(fixture.orders, never()).placeAlgoChild(any());
    }

    @Test
    void cancellationWaitsForTheSchedulerToLinkItsInFlightChild() throws Exception {
        var fixture = new Fixture(List.of(), 0, 0);
        var placing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var cancelRead = new CountDownLatch(1);
        var cancelThread = new AtomicReference<Thread>();
        fixture.onRead =
                () -> {
                    if (Thread.currentThread() == cancelThread.get()) cancelRead.countDown();
                };
        when(fixture.orders.placeAlgoChild(any()))
                .thenAnswer(call -> {
                    placing.countDown();
                    assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                    fixture.childActive.set(true);
                    var child = mock(OrderResponse.class);
                    when(child.orderId()).thenReturn(900L);
                    when(child.status()).thenReturn(OrderStatus.ACCEPTED);
                    return child;
                });
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var scan = executor.submit(fixture.service::scanDueAlgoOrders);
            assertThat(placing.await(5, TimeUnit.SECONDS)).isTrue();
            var cancel =
                    executor.submit(() -> {
                        cancelThread.set(Thread.currentThread());
                        return fixture.service.cancel(new CancelAlgoOrderRequest(7, 701));
                    });
            try {
                assertThat(cancelRead.await(5, TimeUnit.SECONDS)).isTrue();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (cancelThread.get().getState() != Thread.State.BLOCKED
                        && !cancel.isDone()
                        && System.nanoTime() < deadline) Thread.sleep(1);
                assertThat(cancel.isDone()).as("cancel waits for the in-flight slice").isFalse();
                assertThat(cancelThread.get().getState()).isEqualTo(Thread.State.BLOCKED);
            } finally {
                release.countDown();
            }
            scan.get(5, TimeUnit.SECONDS);
            assertThat(cancel.get(5, TimeUnit.SECONDS).status())
                    .isEqualTo(AlgoOrderStatus.CANCELED);
            verify(fixture.orders).cancel(new CancelOrderRequest(7, 900));
            assertThat(fixture.childActive).isFalse();
        } finally {
            release.countDown();
        }
    }

    @Test
    void unknownChildCancellationCannotMarkTheParentCanceledAndCanBeRetried() {
        var fixture = new Fixture(List.of(900L), 0, 0);
        fixture.childActive.set(true);
        var failure = new IllegalStateException("child cancel result unknown");
        doThrow(failure).when(fixture.orders).cancel(any());
        assertThatThrownBy(() -> fixture.service.cancel(new CancelAlgoOrderRequest(7, 701)))
                .isSameAs(failure);
        assertThat(fixture.store.get(7, 701).statusCode())
                .isEqualTo(AlgoOrderStatus.CANCEL_REQUESTED.ordinal());
        assertThat(fixture.store.get(7, 701).activeChildOrderCount()).isEqualTo(1);

        fixture.completeCancellation();
        assertThat(fixture.service.cancel(new CancelAlgoOrderRequest(7, 701)).status())
                .isEqualTo(AlgoOrderStatus.CANCELED);
        verify(fixture.orders, times(2)).cancel(new CancelOrderRequest(7, 900));
    }

    private static final class Fixture {
        final AtomicReference<CoreAlgoOrderView> state;
        final AtomicBoolean childActive = new AtomicBoolean();
        final OrderService orders = mock(OrderService.class);
        final OrderAeronGateway gateway = mock(OrderAeronGateway.class);
        final AeronAlgoOrderStore store;
        final AlgoOrderService service;
        Runnable onRead = () -> {};

        Fixture(List<Long> children, long executed, long pendingChild) {
            long now = System.currentTimeMillis();
            state =
                    new AtomicReference<>(
                            new CoreAlgoOrderView(
                                    701,
                                    7,
                                    "cancel-701",
                                    "1",
                                    1,
                                    CoreOrderSide.BUY,
                                    100,
                                    2,
                                    1,
                                    1,
                                    30,
                                    CoreMarginMode.CROSS,
                                    CorePositionSide.NET,
                                    false,
                                    CoreTimeInForce.GTC,
                                    AlgoOrderStatus.RUNNING.ordinal(),
                                    0,
                                    "",
                                    now,
                                    now,
                                    now,
                                    now,
                                    1,
                                    children,
                                    executed,
                                    0,
                                    0,
                                    pendingChild));
            var properties = new TradingOrderProperties();
            properties.getKafka().setProductLine(ProductLine.SPOT);
            properties.getAlgo().setEnabled(true);
            when(gateway.algoOrder(7, 701))
                    .thenAnswer(call -> {
                        onRead.run();
                        var v = state.get();
                        boolean active = childActive.get() && !v.childOrderIds().isEmpty();
                        return new CoreAlgoOrderView(
                                v.algoOrderId(),
                                v.userId(),
                                v.clientAlgoOrderId(),
                                v.instrumentId(),
                                v.algoTypeCode(),
                                v.side(),
                                v.priceTicks(),
                                v.quantitySteps(),
                                v.childQuantitySteps(),
                                v.intervalSeconds(),
                                v.durationSeconds(),
                                v.marginMode(),
                                v.positionSide(),
                                v.reduceOnly(),
                                v.timeInForce(),
                                v.statusCode(),
                                v.currentOrderId(),
                                v.rejectReason(),
                                v.startAtEpochMillis(),
                                v.nextSliceAtEpochMillis(),
                                v.createdAtEpochMillis(),
                                v.updatedAtEpochMillis(),
                                v.revision(),
                                v.childOrderIds(),
                                v.executedQuantitySteps(),
                                active ? 1 : 0,
                                active ? 1 : 0,
                                v.pendingClosedChildId());
                    });
            when(gateway.algoOrders(anyLong(), anyString(), anyLong(), anyInt()))
                    .thenAnswer(call -> List.of(state.get()));
            when(gateway.tryCommand(eq(CoreMessageType.UPSERT_ALGO_ORDER), any(), eq(7L), any()))
                    .thenAnswer(call -> {
                        applyCommand(call.getArgument(3));
                        return true;
                    });
            when(gateway.command(eq(CoreMessageType.UPSERT_ALGO_ORDER), any(), eq(7L), any()))
                    .thenAnswer(call -> {
                        applyCommand(call.getArgument(3));
                        return null;
                    });
            store = new AeronAlgoOrderStore(gateway, properties);
            service =
                    new AlgoOrderService(
                            properties,
                            orders,
                            store,
                            mock(AlgoOrderProjectionRepository.class),
                            mock(
                                    com.surprising.trading.order.repository
                                            .AeronOrderProjectionRepository.class));
            completeCancellation();
        }

        void applyCommand(byte[] payload) {
            var update =
                    (com.surprising.aeron.protocol.CoreAlgoOrderCommand.Update)
                            CoreAlgoOrderCodec.decodeCommand(payload);
            var v = state.get();
            var children = new java.util.ArrayList<>(v.childOrderIds());
            if (update.appendedChildOrderId() != 0) children.add(update.appendedChildOrderId());
            state.set(
                    new CoreAlgoOrderView(
                            v.algoOrderId(),
                            v.userId(),
                            v.clientAlgoOrderId(),
                            v.instrumentId(),
                            v.algoTypeCode(),
                            v.side(),
                            v.priceTicks(),
                            v.quantitySteps(),
                            v.childQuantitySteps(),
                            v.intervalSeconds(),
                            v.durationSeconds(),
                            v.marginMode(),
                            v.positionSide(),
                            v.reduceOnly(),
                            v.timeInForce(),
                            update.statusCode(),
                            update.currentOrderId(),
                            update.rejectReason(),
                            v.startAtEpochMillis(),
                            update.nextSliceAtEpochMillis(),
                            v.createdAtEpochMillis(),
                            update.updatedAtEpochMillis(),
                            update.expectedRevision() + 1,
                            children,
                            v.executedQuantitySteps(),
                            v.activeQuantitySteps(),
                            v.activeChildOrderCount(),
                            update.appendedChildOrderId() == v.pendingClosedChildId()
                                    ? 0
                                    : v.pendingClosedChildId()));
        }

        void completeCancellation() {
            doAnswer(
                            call -> {
                                childActive.set(false);
                                return null;
                            })
                    .when(orders)
                    .cancel(any());
        }
    }
}
