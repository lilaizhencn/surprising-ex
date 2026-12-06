package com.surprising.aeron.protocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CoreStateQueryCodecTest {

    @Test
    void executionTotalsSurviveOrderAndOpenOrderEncoding() {
        var order =
                new CoreOrderStateView(
                        71,
                        ProductLine.LINEAR_PERPETUAL,
                        7,
                        "BTC-USDT-SWAP",
                        CoreOrderSide.BUY,
                        120,
                        4,
                        3,
                        1,
                        false,
                        CoreMarginMode.CROSS,
                        CorePositionSide.NET,
                        CoreOrderType.LIMIT,
                        CoreTimeInForce.GTC,
                        false,
                        "partial",
                        new UUID(0, 71),
                        0,
                        20,
                        7,
                        0,
                        310,
                        100,
                        110,
                        99,
                        "OPEN",
                        2);
        var decoded =
                CoreStateQueryCodec.decodeOrderState(CoreStateQueryCodec.encodeOrderState(order));
        assertThat(decoded).isEqualTo(order);
        assertThat(decoded.getExecutedValueTicks()).isEqualTo("310");
        assertThat(decoded.getAveragePriceTicks()).isEqualTo("103.333333333333333333");
        assertThat(
                        CoreStateQueryCodec.decodeOpenOrders(
                                        CoreStateQueryCodec.encodeOpenOrders(
                                                new CoreOpenOrdersView(List.of(order))))
                                .orders())
                .containsExactly(order);
    }

    @Test
    void roundTripsStateHashAsExplicitQueryPayload() {
        long stateHash = 0x8877665544332211L;
        assertThat(
                        CoreStateQueryCodec.decodeStateHash(
                                CoreStateQueryCodec.encodeStateHash(stateHash)))
                .isEqualTo(stateHash);
        assertThatThrownBy(() -> CoreStateQueryCodec.decodeStateHash(new byte[Long.BYTES - 1]))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void directOrderEncodingMatchesCollectionWireFormatForUtf8AndOffsetBuffers() {
        for (String clientId :
                new String[] {"", "ascii", "客户é😀", "bad\uD800tail\uDC00", "x".repeat(64)}) {
            CoreOrderStateView order =
                    new CoreOrderStateView(
                            71,
                            ProductLine.SPOT,
                            7,
                            "1",
                            CoreOrderSide.BUY,
                            60_000,
                            2,
                            0,
                            2,
                            false,
                            CoreMarginMode.CROSS,
                            CorePositionSide.NET,
                            CoreOrderType.LIMIT,
                            CoreTimeInForce.GTC,
                            false,
                            clientId,
                            new UUID(0, 71),
                            -10,
                            20,
                            1_000,
                            1_001,
                            99,
                            "OPEN",
                            1);
            byte[] collection =
                    CoreStateQueryCodec.encodeOpenOrders(new CoreOpenOrdersView(List.of(order)));
            byte[] expected = java.util.Arrays.copyOfRange(collection, 8, collection.length);
            assertThat(CoreStateQueryCodec.encodeOrderState(order)).containsExactly(expected);
            ByteBuffer offset =
                    ByteBuffer.allocateDirect(expected.length + 16).order(ByteOrder.LITTLE_ENDIAN);
            offset.putLong(123);
            CoreStateQueryCodec.writeOrderState(offset, order);
            offset.putLong(456).flip();
            assertThat(offset.getLong()).isEqualTo(123);
            byte[] actual = new byte[expected.length];
            offset.get(actual);
            assertThat(actual).containsExactly(expected);
            assertThat(offset.getLong()).isEqualTo(456);
        }
    }

    @Test
    void roundTripsUserAndOrderViews() {
        CoreUserStateView user =
                new CoreUserStateView(
                        ProductLine.LINEAR_PERPETUAL,
                        7,
                        3,
                        CorePositionMode.HEDGE,
                        List.of(new CoreBalanceView("USDT", 900, 100)),
                        List.of(
                                new CoreReservationView(
                                        71,
                                        "1",
                                        ReservationKind.DERIVATIVE_MARGIN,
                                        "USDT",
                                        100,
                                        0,
                                        0,
                                        2)),
                        List.of(
                                new CorePositionView(
                                        "1",
                                        "USDT",
                                        CoreMarginMode.ISOLATED,
                                        CorePositionSide.LONG,
                                        2,
                                        60_000,
                                        120_000,
                                        0,
                                        100)),
                        List.of(new CoreLeverageView("1", CoreMarginMode.ISOLATED, 5_000_000L)));
        CoreOrderStateView order =
                new CoreOrderStateView(
                        71,
                        ProductLine.SPOT,
                        7,
                        "1",
                        CoreOrderSide.BUY,
                        60_000,
                        2,
                        0,
                        2,
                        false,
                        CoreMarginMode.ISOLATED,
                        CorePositionSide.LONG,
                        CoreOrderType.LIMIT,
                        CoreTimeInForce.GTX,
                        true,
                        "客户-71",
                        UUID.fromString("00000000-0000-0000-0000-000000000071"),
                        -10,
                        20,
                        1_000,
                        1_001,
                        99,
                        "OPEN",
                        1);

        assertThat(CoreStateQueryCodec.decodeUserState(CoreStateQueryCodec.encodeUserState(user)))
                .isEqualTo(user);
        assertThat(
                        CoreStateQueryCodec.decodeOrderState(
                                CoreStateQueryCodec.encodeOrderState(order)))
                .isEqualTo(order);
        assertThat(CoreStateQueryCodec.encodedUserStateLength(user))
                .isEqualTo(CoreStateQueryCodec.encodeUserState(user).length);
        assertThat(CoreStateQueryCodec.encodedOrderStateLength(order))
                .isEqualTo(CoreStateQueryCodec.encodeOrderState(order).length);
        ByteBuffer directUser =
                ByteBuffer.allocateDirect(CoreStateQueryCodec.encodedUserStateLength(user))
                        .order(ByteOrder.LITTLE_ENDIAN);
        directUser.put(CoreStateQueryCodec.encodeUserState(user));
        ByteBuffer directOrder =
                ByteBuffer.allocate(CoreStateQueryCodec.encodedOrderStateLength(order))
                        .order(ByteOrder.LITTLE_ENDIAN);
        CoreStateQueryCodec.writeOrderState(directOrder, order);
        assertThat(directUser.position()).isEqualTo(directUser.capacity());
        assertThat(directOrder.position()).isEqualTo(directOrder.capacity());
        directUser.flip();
        byte[] directUserBytes = new byte[directUser.remaining()];
        directUser.get(directUserBytes);
        assertThat(directUserBytes).containsExactly(CoreStateQueryCodec.encodeUserState(user));
        assertThat(directOrder.array())
                .containsExactly(CoreStateQueryCodec.encodeOrderState(order));
        assertThat(
                        CoreStateQueryCodec.decodeClientOrderStateQuery(
                                CoreStateQueryCodec.encodeClientOrderStateQuery("client-71")))
                .isEqualTo("client-71");
    }

    @Test
    void roundTripsFundingProgressQueryAndResponse() {
        assertThat(
                        CoreStateQueryCodec.decodeFundingProgressQuery(
                                CoreStateQueryCodec.encodeFundingProgressQuery("1")))
                .isEqualTo("1");
        CoreFundingProgressView progress = new CoreFundingProgressView(91, false, 42, 128);
        assertThat(CoreFundingProgressCodec.decode(CoreFundingProgressCodec.encode(progress)))
                .isEqualTo(progress);
    }

    @Test
    void roundTripsCommandResultQuery() {
        UUID commandId = UUID.randomUUID();
        assertThat(
                        CoreStateQueryCodec.decodeCommandResultQuery(
                                CoreStateQueryCodec.encodeCommandResultQuery(commandId)))
                .isEqualTo(commandId);
    }

    @Test
    void rejectsTruncatedQueryView() {
        byte[] encoded =
                CoreStateQueryCodec.encodeOrderState(
                        new CoreOrderStateView(
                                1,
                                ProductLine.SPOT,
                                7,
                                "1",
                                CoreOrderSide.BUY,
                                1,
                                1,
                                0,
                                1,
                                false,
                                "OPEN",
                                1));

        assertThatThrownBy(() ->
                        CoreStateQueryCodec.decodeOrderState(
                                java.util.Arrays.copyOf(encoded, encoded.length - 1)))
                .isInstanceOf(ProtocolException.class);
    }

    @Test
    void roundTripsBookStateWithExportWatermark() {
        CoreOrderBookView state =
                new CoreOrderBookView(
                        19, List.of(new CoreBookLevelView("1", CoreOrderSide.SELL, 10, 4, 2)));

        assertThat(
                        CoreStateQueryCodec.decodeOrderBookView(
                                CoreStateQueryCodec.encodeOrderBookView(state)))
                .isEqualTo(state);
    }

    @Test
    void roundTripsBoundedBookQuery() {
        CoreOrderBookQuery query = new CoreOrderBookQuery("1", 25);
        assertThat(
                        CoreStateQueryCodec.decodeOrderBookQuery(
                                CoreStateQueryCodec.encodeOrderBookQuery(query)))
                .isEqualTo(query);
        assertThat(new CoreOrderBookQuery("1", 0).depth()).isEqualTo(30);
        assertThatThrownBy(() -> new CoreOrderBookQuery("", 30))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CoreOrderBookQuery("1", 101))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void roundTripsOrderBookBootstrapPage() {
        CoreOrderBookBootstrapQuery first = new CoreOrderBookBootstrapQuery("", "", 10, 0);
        assertThat(
                        CoreStateQueryCodec.decodeOrderBookBootstrapQuery(
                                CoreStateQueryCodec.encodeOrderBookBootstrapQuery(first)))
                .isEqualTo(first);

        String snapshotId = "00000000-0000-0000-0000-000000000001";
        CoreOrderBookBootstrapPage page =
                new CoreOrderBookBootstrapPage(
                        snapshotId,
                        19,
                        "1",
                        false,
                        List.of(new CoreBookLevelView("1", CoreOrderSide.SELL, 10, 4, 2)));
        assertThat(
                        CoreStateQueryCodec.decodeOrderBookBootstrapPage(
                                CoreStateQueryCodec.encodeOrderBookBootstrapPage(page)))
                .isEqualTo(page);

        assertThatThrownBy(() -> new CoreOrderBookBootstrapQuery("", "1", 10, 30))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void roundTripsOpenOrdersQueryAndView() {
        CoreOpenOrdersQuery query = new CoreOpenOrdersQuery("1", 71, 25);
        assertThat(
                        CoreStateQueryCodec.decodeOpenOrdersQuery(
                                CoreStateQueryCodec.encodeOpenOrdersQuery(query)))
                .isEqualTo(query);

        CoreOrderStateView first =
                new CoreOrderStateView(
                        71,
                        ProductLine.SPOT,
                        7,
                        "1",
                        CoreOrderSide.BUY,
                        60_000,
                        2,
                        0,
                        2,
                        false,
                        CoreMarginMode.ISOLATED,
                        CorePositionSide.LONG,
                        CoreOrderType.LIMIT,
                        CoreTimeInForce.GTX,
                        true,
                        "client-71",
                        UUID.randomUUID(),
                        -10,
                        20,
                        1_000,
                        1_001,
                        99,
                        "OPEN",
                        1);
        CoreOrderStateView second =
                new CoreOrderStateView(
                        70,
                        ProductLine.SPOT,
                        7,
                        "1",
                        CoreOrderSide.SELL,
                        61_000,
                        1,
                        0,
                        1,
                        false,
                        CoreMarginMode.ISOLATED,
                        CorePositionSide.LONG,
                        CoreOrderType.LIMIT,
                        CoreTimeInForce.GTC,
                        false,
                        "client-70",
                        UUID.randomUUID(),
                        -10,
                        20,
                        1_000,
                        1_001,
                        98,
                        "OPEN",
                        1);
        CoreOpenOrdersView view = new CoreOpenOrdersView(List.of(first, second));
        assertThat(CoreStateQueryCodec.decodeOpenOrders(CoreStateQueryCodec.encodeOpenOrders(view)))
                .isEqualTo(view);
        assertThat(CoreStateQueryCodec.encodedOpenOrdersLength(view))
                .isEqualTo(CoreStateQueryCodec.encodeOpenOrders(view).length);
    }

    @Test
    void rejectsTruncatedOpenOrdersView() {
        CoreOrderStateView order =
                new CoreOrderStateView(
                        71,
                        ProductLine.SPOT,
                        7,
                        "1",
                        CoreOrderSide.BUY,
                        60_000,
                        2,
                        0,
                        2,
                        false,
                        "OPEN",
                        1);
        byte[] encoded =
                CoreStateQueryCodec.encodeOpenOrders(new CoreOpenOrdersView(List.of(order)));
        assertThatThrownBy(() ->
                        CoreStateQueryCodec.decodeOpenOrders(
                                java.util.Arrays.copyOf(encoded, encoded.length - 1)))
                .isInstanceOf(ProtocolException.class);
    }

    @Test
    void roundTripsCommandResultOrdersAndExecutions() {
        CoreOrderStateView order =
                new CoreOrderStateView(
                        71,
                        ProductLine.SPOT,
                        7,
                        "1",
                        CoreOrderSide.BUY,
                        60_000,
                        2,
                        1,
                        1,
                        false,
                        CoreMarginMode.CROSS,
                        CorePositionSide.NET,
                        CoreOrderType.LIMIT,
                        CoreTimeInForce.GTC,
                        false,
                        "client-71",
                        UUID.randomUUID(),
                        -10,
                        20,
                        1_000,
                        1_001,
                        99,
                        "OPEN",
                        1);
        CoreExecutionView execution = new CoreExecutionView(71, 70, 7, 8, 60_000, 1);
        CoreCommandResultView result =
                new CoreCommandResultView(List.of(order), List.of(execution));

        assertThat(CoreCommandResultCodec.decode(CoreCommandResultCodec.encode(result)))
                .isEqualTo(result);
    }

    @Test
    void rejectsTruncatedCommandResult() {
        CoreCommandResultView result = new CoreCommandResultView(List.of(), List.of());
        byte[] encoded = CoreCommandResultCodec.encode(result);

        assertThatThrownBy(() ->
                        CoreCommandResultCodec.decode(
                                java.util.Arrays.copyOf(encoded, encoded.length - 1)))
                .isInstanceOf(ProtocolException.class);
    }
}
