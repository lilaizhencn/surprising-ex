package com.surprising.aeron.protocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class TradingOrderBatchCodecTest {

    @Test
    void cancelAndAmendSlotsSurviveResizeFailureAndPublicValueRetention() {
        var cancels = CancelOrderBatchCommand.commandSlot();
        byte[] cancelBytes =
                encodeWithSpareTail(
                        TradingOrderBatchCodec.encodeCancelOrderBatch(
                                new CancelOrderBatchCommand(
                                        List.of(
                                                new CancelOrderCommand(17),
                                                new CancelOrderCommand(18)))));
        TradingOrderBatchCodec.decodeCancelOrderBatchInto(cancelBytes, 40, cancels);
        var firstCancelSlot = cancels.orders().getFirst();
        var retainedCancel = new CancelOrderBatchCommand(cancels.orders());
        byte[] one =
                TradingOrderBatchCodec.encodeCancelOrderBatch(
                        new CancelOrderBatchCommand(List.of(new CancelOrderCommand(19))));
        TradingOrderBatchCodec.decodeCancelOrderBatchInto(one, cancels);
        assertThat(cancels.orders().getFirst()).isSameAs(firstCancelSlot);
        assertThat(cancels.orders().getFirst().orderId()).isEqualTo(19);
        assertThat(retainedCancel.orders())
                .containsExactly(new CancelOrderCommand(17), new CancelOrderCommand(18));
        assertThatThrownBy(() ->
                        TradingOrderBatchCodec.decodeCancelOrderBatchInto(
                                one, one.length - 1, cancels))
                .isInstanceOf(ProtocolException.class);
        assertThat(cancels.orders()).isEmpty();

        var amend = new AmendOrderCommand(17, 21, "client", 99L, 2L, CoreTimeInForce.GTC, (byte) 1);
        var amendments = AmendOrderBatchCommand.commandSlot();
        byte[] original =
                TradingOrderBatchCodec.encodeAmendOrderBatch(
                        new AmendOrderBatchCommand(List.of(amend)));
        byte[] spare = encodeWithSpareTail(original);
        TradingOrderBatchCodec.decodeAmendOrderBatchInto(spare, original.length, amendments);
        var firstAmendSlot = amendments.orders().getFirst();
        var retainedAmend = new AmendOrderBatchCommand(amendments.orders());
        TradingOrderBatchCodec.decodeAmendOrderBatchInto(spare, original.length, amendments);
        assertThat(amendments.orders().getFirst()).isSameAs(firstAmendSlot).isEqualTo(amend);
        assertThatThrownBy(() ->
                        TradingOrderBatchCodec.decodeAmendOrderBatchInto(
                                spare, original.length - 1, amendments))
                .isInstanceOf(ProtocolException.class);
        assertThat(amendments.orders()).isEmpty();
        assertThat(retainedAmend.orders()).containsExactly(amend);
        TradingOrderBatchCodec.decodeAmendOrderBatchInto(original, amendments);
        assertThat(amendments.orders().getFirst()).isEqualTo(amend);
    }

    private static byte[] encodeWithSpareTail(byte[] bytes) {
        byte[] buffer = java.util.Arrays.copyOf(bytes, bytes.length + 17);
        java.util.Arrays.fill(buffer, bytes.length, buffer.length, (byte) 127);
        return buffer;
    }

    @Test
    void decodedBatchOwnsItsArrayAndExternalListsRemainDefensivelyCopied() {
        var external =
                new ArrayList<>(List.of(new CancelOrderCommand(17), new CancelOrderCommand(18)));
        var command = new CancelOrderBatchCommand(external);
        external.clear();
        byte[] bytes = TradingOrderBatchCodec.encode(command);
        var decoded = TradingOrderBatchCodec.decodeCancelOrderBatch(bytes);
        Arrays.fill(bytes, (byte) 0);
        assertThat(decoded).isEqualTo(command);
        assertThatThrownBy(() -> decoded.orders().set(0, new CancelOrderCommand(19)))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> decoded.orders().remove(0))
                .isInstanceOf(UnsupportedOperationException.class);
        Object[] copy = decoded.orders().toArray();
        copy[0] = null;
        assertThat(decoded.orders().getFirst().orderId()).isEqualTo(17);
    }

    @Test
    void reusedOrderCursorPreservesEveryItemAndOwnsEncodedBytes() {
        var first =
                new CoreOrderStateView(
                        701,
                        ProductLine.SPOT,
                        7,
                        "1",
                        CoreOrderSide.BUY,
                        1_000,
                        2,
                        0,
                        2,
                        false,
                        "OPEN",
                        3);
        var second =
                new CoreOrderStateView(
                        702,
                        ProductLine.SPOT,
                        8,
                        "2",
                        CoreOrderSide.SELL,
                        99,
                        3,
                        3,
                        0,
                        false,
                        "FILLED",
                        4);
        var orders = new CoreOrderStateView[] {first, null, second};
        var current = new CoreOrderStateView[1];
        var cursor =
                (CoreOrderStateSource)
                        java.lang.reflect.Proxy.newProxyInstance(
                                CoreOrderStateSource.class.getClassLoader(),
                                new Class<?>[] {CoreOrderStateSource.class},
                                (proxy, method, args) -> method.invoke(current[0], args));
        var source =
                new TradingOrderBatchCodec.ResultSource() {
                    public int size() {
                        return 3;
                    }

                    public long orderId(int i) {
                        return i == 0 ? 701 : i == 1 ? 999 : 702;
                    }

                    public long originalOrderId(int i) {
                        return 0;
                    }

                    public long replacementOrderId(int i) {
                        return 0;
                    }

                    public ResponseStatus status(int i) {
                        return i == 1 ? ResponseStatus.REJECTED : ResponseStatus.APPLIED;
                    }

                    public CoreResultCode resultCode(int i) {
                        return i == 1 ? CoreResultCode.ORDER_NOT_FOUND : CoreResultCode.NONE;
                    }

                    public CoreOrderStateSource order(int i) {
                        current[0] = orders[i];
                        return current[0] == null ? null : cursor;
                    }

                    public int executionCount(int i) {
                        return 0;
                    }

                    public void writeExecutions(int i, ByteBuffer output) {}
                };
        var expected =
                new CoreOrderBatchResult(
                        java.util.stream.IntStream.range(0, 3)
                                .mapToObj(i ->
                                        new CoreOrderBatchResult.Item(
                                                i,
                                                source.orderId(i),
                                                0,
                                                0,
                                                source.status(i),
                                                source.resultCode(i),
                                                orders[i],
                                                List.of()))
                                .toList());
        byte[] encoded = TradingOrderBatchCodec.encodeResultSource(source);
        current[0] = null;
        Arrays.fill(orders, null);
        assertThat(encoded).isEqualTo(TradingOrderBatchCodec.encodeResult(expected));
        assertThat(TradingOrderBatchCodec.decodeResult(encoded)).isEqualTo(expected);
    }

    @Test
    void rawExecutionSourcePreservesWireFormatAndEnforcesFrameBounds() {
        var order =
                new CoreOrderStateView(
                        701,
                        ProductLine.LINEAR_PERPETUAL,
                        7,
                        "1",
                        CoreOrderSide.BUY,
                        1_000,
                        2,
                        0,
                        2,
                        false,
                        "FILLED",
                        3);
        var executions =
                List.of(
                        new CoreExecutionView(701, 702, 7, 8, 999, 1),
                        new CoreExecutionView(701, 703, 7, 9, 1_000, 1));
        var items =
                List.of(
                        new CoreOrderBatchResult.Item(
                                0,
                                701,
                                0,
                                0,
                                ResponseStatus.APPLIED,
                                CoreResultCode.NONE,
                                order,
                                executions),
                        new CoreOrderBatchResult.Item(
                                1,
                                704,
                                0,
                                0,
                                ResponseStatus.REJECTED,
                                CoreResultCode.ORDER_NOT_FOUND,
                                null,
                                List.of()));
        class Source implements TradingOrderBatchCodec.ResultSource {
            int declaredCount = 2;

            public int size() {
                return items.size();
            }

            public long orderId(int i) {
                return items.get(i).orderId();
            }

            public long originalOrderId(int i) {
                return 0;
            }

            public long replacementOrderId(int i) {
                return 0;
            }

            public ResponseStatus status(int i) {
                return items.get(i).status();
            }

            public CoreResultCode resultCode(int i) {
                return items.get(i).resultCode();
            }

            public CoreOrderStateView order(int i) {
                return items.get(i).order();
            }

            public int executionCount(int i) {
                return i == 0 ? declaredCount : 0;
            }

            public void writeExecutions(int i, ByteBuffer output) {
                for (var e : items.get(i).executions()) {
                    output.putLong(e.takerOrderId())
                            .putLong(e.makerOrderId())
                            .putLong(e.takerUserId())
                            .putLong(e.makerUserId())
                            .putLong(e.priceTicks())
                            .putLong(e.quantitySteps());
                }
            }
        }
        var source = new Source();
        var expected = new CoreOrderBatchResult(items);
        byte[] encoded = TradingOrderBatchCodec.encodeResultSource(source);
        assertThat(encoded).isEqualTo(TradingOrderBatchCodec.encodeResult(expected));
        assertThat(TradingOrderBatchCodec.decodeResult(encoded)).isEqualTo(expected);
        source.declaredCount = 3;
        assertThatThrownBy(() -> TradingOrderBatchCodec.encodeResultSource(source))
                .isInstanceOf(IllegalArgumentException.class);
        source.declaredCount = 1;
        assertThatThrownBy(() -> TradingOrderBatchCodec.encodeResultSource(source))
                .isInstanceOf(java.nio.BufferOverflowException.class);
        source.declaredCount = -1;
        assertThatThrownBy(() -> TradingOrderBatchCodec.encodeResultSource(source))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void ownerLocalResultEncodingValidatesIndexesAndDoesNotRetainTheList() {
        var item =
                new CoreOrderBatchResult.Item(
                        0, 42, 0, 0, ResponseStatus.APPLIED, CoreResultCode.NONE, null, List.of());
        var items = new ArrayList<>(List.of(item));
        byte[] expected = TradingOrderBatchCodec.encodeResult(new CoreOrderBatchResult(items));
        byte[] actual = TradingOrderBatchCodec.encodeResultItems(items);
        items.clear();
        assertThat(actual).isEqualTo(expected);
        assertThat(TradingOrderBatchCodec.decodeResult(actual).items()).containsExactly(item);
        assertThatThrownBy(() -> TradingOrderBatchCodec.encodeResultItems(items))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TradingOrderBatchCodec.encodeResultItems(List.of(item, item)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TradingOrderBatchCodec.encodeResultItems(null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void statusScanFindsAMiddleRejectionWithoutSkippingAnyFrameBoundary() {
        var items =
                List.of(
                        new CoreOrderBatchResult.Item(
                                0,
                                1,
                                0,
                                0,
                                ResponseStatus.APPLIED,
                                CoreResultCode.NONE,
                                null,
                                List.of()),
                        new CoreOrderBatchResult.Item(
                                1,
                                2,
                                0,
                                0,
                                ResponseStatus.REJECTED,
                                CoreResultCode.ORDER_NOT_FOUND,
                                null,
                                List.of()),
                        new CoreOrderBatchResult.Item(
                                2,
                                3,
                                0,
                                0,
                                ResponseStatus.APPLIED,
                                CoreResultCode.NONE,
                                null,
                                List.of()));
        byte[] encoded = TradingOrderBatchCodec.encodeResult(new CoreOrderBatchResult(items));
        var response = new CoreResponse(ResponseStatus.APPLIED, 1, encoded);
        assertThat(TradingOrderBatchCodec.firstNonAppliedItem(response, 3)).isOne();
        for (int length = 0; length < encoded.length; length++) {
            var truncated =
                    new CoreResponse(ResponseStatus.APPLIED, 1, Arrays.copyOf(encoded, length));
            assertThatThrownBy(() -> TradingOrderBatchCodec.firstNonAppliedItem(truncated, 3))
                    .isInstanceOf(ProtocolException.class);
        }
        assertThatThrownBy(() -> TradingOrderBatchCodec.firstNonAppliedItem(response, 2))
                .isInstanceOf(ProtocolException.class);
        var applied =
                new CoreResponse(
                        ResponseStatus.APPLIED,
                        1,
                        TradingOrderBatchCodec.encodeResult(
                                new CoreOrderBatchResult(List.of(items.getFirst()))));
        assertThat(TradingOrderBatchCodec.firstNonAppliedItem(applied, 1)).isEqualTo(-1);
    }

    @Test
    void batchItemsHaveExactlyTheSingleCommandWireFormatAndCannotReadAcrossFrameBoundaries() {
        var orders = List.of(place(901, "客户-😀"), place(902, "second"));
        byte[] encoded =
                TradingOrderBatchCodec.encodePlaceOrderBatch(new PlaceOrderBatchCommand(orders));
        ByteBuffer frames = ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN);
        frames.position(8);
        for (int index = 0; index < orders.size(); index++) {
            assertThat(frames.getInt()).isEqualTo(index);
            int length = frames.getInt();
            byte[] frame = new byte[length];
            frames.get(frame);
            assertThat(frame).isEqualTo(TradingCommandCodec.encodePlaceOrder(orders.get(index)));
        }
        assertThat(TradingOrderBatchCodec.decodePlaceOrderBatch(encoded).orders())
                .isEqualTo(orders);
        byte[] malformed = encoded.clone();
        ByteBuffer view = ByteBuffer.wrap(malformed).order(ByteOrder.LITTLE_ENDIAN);
        view.putInt(12, view.getInt(12) - 1);
        assertThatThrownBy(() -> TradingOrderBatchCodec.decodePlaceOrderBatch(malformed))
                .isInstanceOf(ProtocolException.class)
                .hasMessageContaining("truncated");
    }

    @Test
    void offsetDecodersRejectTruncatedRangesEvenWhenBackingArrayContainsTheMissingBytes() {
        byte[] order = TradingCommandCodec.encodePlaceOrder(place(903, "bounded"));
        byte[] surrounding = new byte[order.length + 16];
        System.arraycopy(order, 0, surrounding, 8, order.length);
        assertThat(TradingCommandCodec.decodePlaceOrder(surrounding, 8, order.length))
                .isEqualTo(place(903, "bounded"));
        for (int length = 0; length < order.length; length++) {
            int truncatedLength = length;
            assertThatThrownBy(() ->
                            TradingCommandCodec.decodePlaceOrder(surrounding, 8, truncatedLength))
                    .isInstanceOf(ProtocolException.class);
        }
    }

    @Test
    void roundTripsVersionedLengthPrefixedCanonicalBatchCommandsAndResults() {
        PlaceOrderCommand place = place(701, "place-701");
        CancelOrderCommand cancel = new CancelOrderCommand(701);
        AmendOrderCommand amend =
                new AmendOrderCommand(
                        701, 702, "amend-702", 1_100L, 2L, CoreTimeInForce.GTC, false);

        PlaceOrderBatchCommand places = new PlaceOrderBatchCommand(List.of(place));
        CancelOrderBatchCommand cancels = new CancelOrderBatchCommand(List.of(cancel));
        AmendOrderBatchCommand amends = new AmendOrderBatchCommand(List.of(amend));

        assertThat(
                        TradingOrderBatchCodec.decodePlaceOrderBatch(
                                TradingOrderBatchCodec.encodePlaceOrderBatch(places)))
                .isEqualTo(places);
        assertThat(
                        TradingOrderBatchCodec.decodeCancelOrderBatch(
                                TradingOrderBatchCodec.encodeCancelOrderBatch(cancels)))
                .isEqualTo(cancels);
        assertThat(
                        TradingOrderBatchCodec.decodeAmendOrderBatch(
                                TradingOrderBatchCodec.encodeAmendOrderBatch(amends)))
                .isEqualTo(amends);

        CoreOrderStateView order =
                new CoreOrderStateView(
                        701,
                        ProductLine.LINEAR_PERPETUAL,
                        7,
                        "1",
                        CoreOrderSide.BUY,
                        1_000,
                        2,
                        1,
                        1,
                        false,
                        "OPEN",
                        2);
        CoreOrderBatchResult result =
                new CoreOrderBatchResult(
                        List.of(
                                new CoreOrderBatchResult.Item(
                                        0,
                                        701,
                                        0,
                                        0,
                                        ResponseStatus.APPLIED,
                                        CoreResultCode.NONE,
                                        order,
                                        List.of()),
                                new CoreOrderBatchResult.Item(
                                        1,
                                        701,
                                        0,
                                        0,
                                        ResponseStatus.REJECTED,
                                        CoreResultCode.DUPLICATE_ORDER_ID,
                                        null,
                                        List.of())));
        assertThat(TradingOrderBatchCodec.decodeResult(TradingOrderBatchCodec.encodeResult(result)))
                .isEqualTo(result);
    }

    @Test
    void rejectsEmptyAndOverLimitBatchCommands() {
        assertThatThrownBy(() -> new PlaceOrderBatchCommand(List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CancelOrderBatchCommand(List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AmendOrderBatchCommand(List.of()))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() ->
                        new PlaceOrderBatchCommand(
                                repeatedPlaces(PlaceOrderBatchCommand.MAX_ORDERS + 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
                        new CancelOrderBatchCommand(
                                repeatedCancels(CancelOrderBatchCommand.MAX_ORDERS + 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
                        new AmendOrderBatchCommand(
                                repeatedAmends(AmendOrderBatchCommand.MAX_ORDERS + 1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsMalformedTruncatedTrailingVersionAndOversizedFrames() {
        byte[] valid =
                TradingOrderBatchCodec.encodePlaceOrderBatch(
                        new PlaceOrderBatchCommand(List.of(place(702, "place-702"))));

        assertThatThrownBy(() ->
                        TradingOrderBatchCodec.decodePlaceOrderBatch(
                                Arrays.copyOf(valid, valid.length - 1)))
                .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() ->
                        TradingOrderBatchCodec.decodePlaceOrderBatch(
                                Arrays.copyOf(valid, valid.length + 1)))
                .isInstanceOf(ProtocolException.class);

        byte[] unsupportedVersion = valid.clone();
        ByteBuffer.wrap(unsupportedVersion).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 2);
        assertThatThrownBy(() -> TradingOrderBatchCodec.decodePlaceOrderBatch(unsupportedVersion))
                .isInstanceOf(ProtocolException.class);

        byte[] negativeLength = valid.clone();
        ByteBuffer.wrap(negativeLength).order(ByteOrder.LITTLE_ENDIAN).putInt(12, -1);
        assertThatThrownBy(() -> TradingOrderBatchCodec.decodePlaceOrderBatch(negativeLength))
                .isInstanceOf(ProtocolException.class);

        assertThatThrownBy(() ->
                        TradingOrderBatchCodec.decodePlaceOrderBatch(
                                new byte[TradingOrderBatchCodec.MAX_BATCH_PAYLOAD_BYTES + 1]))
                .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() ->
                        TradingOrderBatchCodec.decodeResult(
                                new byte[TradingOrderBatchCodec.MAX_BATCH_RESPONSE_BYTES + 1]))
                .isInstanceOf(ProtocolException.class);

        List<CoreExecutionView> oversizedExecutions =
                java.util.stream.IntStream.range(0, 100_000)
                        .mapToObj(index -> new CoreExecutionView(1, 2, 3, 4, 5, 6))
                        .toList();
        CoreOrderBatchResult oversizedResult =
                new CoreOrderBatchResult(
                        List.of(
                                new CoreOrderBatchResult.Item(
                                        0,
                                        702,
                                        0,
                                        0,
                                        ResponseStatus.APPLIED,
                                        CoreResultCode.NONE,
                                        null,
                                        oversizedExecutions)));
        assertThatThrownBy(() -> TradingOrderBatchCodec.encodeResult(oversizedResult))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsDuplicateAndMissingResultIndexes() {
        CoreOrderBatchResult result =
                new CoreOrderBatchResult(
                        List.of(
                                new CoreOrderBatchResult.Item(
                                        0,
                                        701,
                                        0,
                                        0,
                                        ResponseStatus.APPLIED,
                                        CoreResultCode.NONE,
                                        null,
                                        List.of()),
                                new CoreOrderBatchResult.Item(
                                        1,
                                        702,
                                        0,
                                        0,
                                        ResponseStatus.APPLIED,
                                        CoreResultCode.NONE,
                                        null,
                                        List.of())));
        byte[] encoded = TradingOrderBatchCodec.encodeResult(result);

        byte[] duplicate = encoded.clone();
        ByteBuffer duplicateBuffer = ByteBuffer.wrap(duplicate).order(ByteOrder.LITTLE_ENDIAN);
        int firstFrameLength = duplicateBuffer.getInt(Integer.BYTES * 2);
        int secondFrameIndex = Integer.BYTES * 3 + firstFrameLength;
        duplicateBuffer.putInt(secondFrameIndex, 0);
        assertThatThrownBy(() -> TradingOrderBatchCodec.decodeResult(duplicate))
                .isInstanceOf(ProtocolException.class);

        byte[] missing = encoded.clone();
        ByteBuffer missingBuffer = ByteBuffer.wrap(missing).order(ByteOrder.LITTLE_ENDIAN);
        missingBuffer.putInt(Integer.BYTES, 3);
        assertThatThrownBy(() -> TradingOrderBatchCodec.decodeResult(missing))
                .isInstanceOf(ProtocolException.class);
    }

    private static PlaceOrderCommand place(long orderId, String clientOrderId) {
        return new PlaceOrderCommand(
                orderId,
                "1",
                CoreOrderSide.BUY,
                1_000,
                1,
                false,
                CoreMarginMode.CROSS,
                CorePositionSide.NET,
                CoreOrderType.LIMIT,
                CoreTimeInForce.GTC,
                false,
                clientOrderId);
    }

    private static List<PlaceOrderCommand> repeatedPlaces(int count) {
        List<PlaceOrderCommand> result = new ArrayList<>(count);
        for (int index = 0; index < count; index++)
            result.add(place(800 + index, "place-" + index));
        return result;
    }

    private static List<CancelOrderCommand> repeatedCancels(int count) {
        List<CancelOrderCommand> result = new ArrayList<>(count);
        for (int index = 0; index < count; index++) result.add(new CancelOrderCommand(900 + index));
        return result;
    }

    private static List<AmendOrderCommand> repeatedAmends(int count) {
        List<AmendOrderCommand> result = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            result.add(
                    new AmendOrderCommand(
                            1_000 + index,
                            2_000 + index,
                            "amend-" + index,
                            1_000L,
                            null,
                            null,
                            null));
        }
        return result;
    }
}
