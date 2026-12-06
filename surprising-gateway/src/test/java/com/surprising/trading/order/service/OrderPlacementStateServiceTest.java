package com.surprising.trading.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.order.config.TradingOrderProperties;
import java.util.List;
import org.junit.jupiter.api.Test;

class OrderPlacementStateServiceTest {

    private static OrderService service(OrderAeronGateway aeron) {
        return new OrderService(
                new TradingOrderProperties(), null, aeron, null, null, null, null, null);
    }

    @Test
    void closeSelectsSymbolMarginAndSideFromTheSameHedgeSnapshot() {
        OrderAeronGateway aeron = mock(OrderAeronGateway.class);
        when(aeron.userState(1001L))
                .thenReturn(
                        new CoreUserStateView(
                                ProductLine.LINEAR_PERPETUAL,
                                1001,
                                7,
                                CorePositionMode.HEDGE,
                                List.of(),
                                List.of(),
                                List.of(
                                        position(
                                                "2",
                                                CoreMarginMode.ISOLATED,
                                                CorePositionSide.SHORT,
                                                -9),
                                        position(
                                                "1",
                                                CoreMarginMode.CROSS,
                                                CorePositionSide.SHORT,
                                                -8),
                                        position(
                                                "1",
                                                CoreMarginMode.ISOLATED,
                                                CorePositionSide.LONG,
                                                7),
                                        position(
                                                "1",
                                                CoreMarginMode.ISOLATED,
                                                CorePositionSide.SHORT,
                                                0),
                                        position(
                                                "1",
                                                CoreMarginMode.ISOLATED,
                                                CorePositionSide.SHORT,
                                                -5))));
        var service = service(aeron);

        var result =
                service.requireClosePosition(
                        ProductLine.LINEAR_PERPETUAL,
                        1001,
                        "1",
                        MarginMode.ISOLATED,
                        PositionSide.SHORT);

        assertThat(result).isEqualTo(-5);
        verify(aeron).userState(1001);
        verifyNoMoreInteractions(aeron);
    }

    @Test
    void closeRejectsHedgeWithoutSideBeforeLookingForAnOpenPosition() {
        OrderAeronGateway aeron = mock(OrderAeronGateway.class);
        when(aeron.userState(1001L))
                .thenReturn(
                        new CoreUserStateView(
                                ProductLine.LINEAR_PERPETUAL,
                                1001,
                                7,
                                CorePositionMode.HEDGE,
                                List.of(),
                                List.of(),
                                List.of()));
        assertThatThrownBy(() ->
                        service(aeron)
                                .requireClosePosition(
                                        ProductLine.LINEAR_PERPETUAL, 1001, "1", null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("positionSide LONG or SHORT is required in HEDGE position mode");
        verify(aeron).userState(1001);
        verifyNoMoreInteractions(aeron);
    }

    @Test
    void closeRejectsFlatPositionAndSpotWithoutSubmittingAnything() {
        OrderAeronGateway aeron = mock(OrderAeronGateway.class);
        var service = service(aeron);
        assertThatThrownBy(
                        () -> service.requireClosePosition(ProductLine.SPOT, 1001, "1", null, null))
                .hasMessage("open position not found");
        verifyNoInteractions(aeron);
        when(aeron.userState(1001L))
                .thenReturn(
                        new CoreUserStateView(
                                ProductLine.LINEAR_PERPETUAL,
                                1001,
                                7,
                                List.of(),
                                List.of(),
                                List.of(
                                        position(
                                                "1",
                                                CoreMarginMode.CROSS,
                                                CorePositionSide.NET,
                                                0))));
        assertThatThrownBy(() ->
                        service.requireClosePosition(
                                ProductLine.LINEAR_PERPETUAL, 1001, "1", null, null))
                .hasMessage("open position not found");
    }

    private static CorePositionView position(
            String instrumentId, CoreMarginMode margin, CorePositionSide side, long qty) {
        return new CorePositionView(instrumentId, "USDT", margin, side, qty, 100, 500, 0, 50);
    }

    @Test
    void mismatchedProductLineFailsClosed() {
        OrderAeronGateway aeron = mock(OrderAeronGateway.class);
        when(aeron.userState(1001L))
                .thenReturn(
                        new CoreUserStateView(
                                ProductLine.LINEAR_PERPETUAL,
                                1001L,
                                7L,
                                List.of(),
                                List.of(),
                                List.of()));
        OrderService service = service(aeron);

        assertThatThrownBy(() ->
                        service.requireClosePosition(
                                ProductLine.LINEAR_DELIVERY, 1001L, "1", null, null))
                .hasMessageContaining("product line mismatch");
    }

    @Test
    void missingAeronUserStateFailsClosed() {
        OrderAeronGateway aeron = mock(OrderAeronGateway.class);
        OrderService service = service(aeron);

        assertThatThrownBy(() ->
                        service.requireClosePosition(
                                ProductLine.LINEAR_PERPETUAL, 1001L, "1", null, null))
                .hasMessageContaining("Aeron user state not found");
    }
}
