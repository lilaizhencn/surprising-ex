package com.surprising.aeron.protocol;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.function.*;

public final class TradingOrderBatchCodec {
    public static final int MAX_BATCH_PAYLOAD_BYTES = 1 * 1024 * 1024;
    public static final int MAX_BATCH_RESPONSE_BYTES = 4 * 1024 * 1024;
    private static final int FRAME_LENGTH_BYTES = Integer.BYTES;
    private static final int RESULT_EXECUTION_LENGTH = Long.BYTES * 6;

    private TradingOrderBatchCodec() {}

    public static byte[] encodePlaceOrderBatch(PlaceOrderBatchCommand command) {
        return encodeCommand(
                command.orders(),
                TradingCommandCodec::encodedPlaceOrderLength,
                TradingCommandCodec::writePlaceOrder);
    }

    public static byte[] encodeCancelOrderBatch(CancelOrderBatchCommand command) {
        List<CancelOrderCommand> orders = command.orders();
        LittleEndianWriter buffer =
                new LittleEndianWriter(
                        new byte
                                [Integer.BYTES * 2
                                        + orders.size() * (Integer.BYTES * 2 + Long.BYTES)]);
        buffer.putInt(PlaceOrderBatchCommand.WIRE_VERSION).putInt(orders.size());
        for (int index = 0; index < orders.size(); index++) {
            buffer.putInt(index).putInt(Long.BYTES).putLong(orders.get(index).orderId());
        }
        return buffer.bytes;
    }

    public static byte[] encodeAmendOrderBatch(AmendOrderBatchCommand command) {
        return encodeCommand(
                command.orders(),
                TradingCommandCodec::encodedAmendOrderLength,
                TradingCommandCodec::writeAmendOrder);
    }

    public static byte[] encode(PlaceOrderBatchCommand command) {
        return encodePlaceOrderBatch(command);
    }

    public static byte[] encode(CancelOrderBatchCommand command) {
        return encodeCancelOrderBatch(command);
    }

    public static byte[] encode(AmendOrderBatchCommand command) {
        return encodeAmendOrderBatch(command);
    }

    public static PlaceOrderBatchCommand decodePlaceOrderBatch(byte[] encoded) {
        return decodePlaceOrderBatch(encoded, encoded == null ? 0 : encoded.length);
    }

    public static PlaceOrderBatchCommand decodePlaceOrderBatch(byte[] encoded, int payloadLength) {
        return new PlaceOrderBatchCommand(
                decodeCommand(
                        encoded,
                        payloadLength,
                        PlaceOrderBatchCommand.MAX_ORDERS,
                        TradingCommandCodec::decodePlaceOrder));
    }

    public static PlaceOrderBatchCommand decodePlaceOrderBatchInto(
            byte[] encoded, PlaceOrderBatchCommand target) {
        return decodePlaceOrderBatchInto(encoded, encoded == null ? 0 : encoded.length, target);
    }

    @FunctionalInterface
    private interface BatchSlotDecoder<B> {
        void decode(byte[] encoded, int offset, int length, B target, int index);
    }

    private static <B> B decodeVariableBatchInto(
            byte[] encoded,
            int payloadLength,
            B target,
            int wireVersion,
            int maxOrders,
            Runnable clearTarget,
            java.util.function.IntConsumer setCount,
            BatchSlotDecoder<B> itemDecoder) {
        CoreGuards.rejectIf(target == null, "decoder batch slot is required");
        clearTarget.run();
        if (encoded == null
                || payloadLength > encoded.length
                || payloadLength < 8
                || payloadLength > MAX_BATCH_PAYLOAD_BYTES)
            throw new ProtocolException("invalid order batch payload");
        if (littleInt(encoded, 0) != wireVersion)
            throw new ProtocolException("unsupported order batch version");
        int count = littleInt(encoded, 4);
        if (count <= 0 || count > maxOrders)
            throw new ProtocolException("invalid order batch count");
        setCount.accept(count);
        int offset = 8;
        try {
            for (int index = 0; index < count; index++) {
                if (offset > payloadLength - 8)
                    throw new ProtocolException("truncated command item");
                if (littleInt(encoded, offset) != index)
                    throw new ProtocolException("order batch indexes must be contiguous");
                int length = littleInt(encoded, offset + 4);
                offset += 8;
                if (length <= 0 || length > payloadLength - offset)
                    throw new ProtocolException("invalid command item length");
                itemDecoder.decode(encoded, offset, length, target, index);
                offset += length;
            }
            if (offset != payloadLength) throw new ProtocolException("trailing order batch bytes");
            return target;
        } catch (IllegalArgumentException invalid) {
            clearTarget.run();
            throw invalid instanceof ProtocolException
                    ? invalid
                    : new ProtocolException("invalid order batch item: " + invalid.getMessage());
        }
    }

    public static PlaceOrderBatchCommand decodePlaceOrderBatchInto(
            byte[] encoded, int payloadLength, PlaceOrderBatchCommand target) {
        CoreGuards.rejectIf(target == null, "decoder batch slot is required");
        return decodeVariableBatchInto(
                encoded,
                payloadLength,
                target,
                PlaceOrderBatchCommand.WIRE_VERSION,
                PlaceOrderBatchCommand.MAX_ORDERS,
                target::clearCommandSlot,
                target::activeCount,
                (buf, off, len, dst, idx) ->
                        TradingCommandCodec.decodePlaceOrderInto(
                                buf, off, len, dst.orderSlot(idx)));
    }

    private static final java.lang.invoke.VarHandle INT_LE =
            java.lang.invoke.MethodHandles.byteArrayViewVarHandle(
                    int[].class, ByteOrder.LITTLE_ENDIAN);

    private static int littleInt(byte[] bytes, int offset) {
        return (int) INT_LE.get(bytes, offset);
    }

    public static CancelOrderBatchCommand decodeCancelOrderBatch(byte[] encoded) {
        return decodeCancelOrderBatch(encoded, encoded == null ? 0 : encoded.length);
    }

    public static CancelOrderBatchCommand decodeCancelOrderBatch(
            byte[] encoded, int payloadLength) {
        return new CancelOrderBatchCommand(
                decodeCommand(
                        encoded,
                        payloadLength,
                        CancelOrderBatchCommand.MAX_ORDERS,
                        TradingCommandCodec::decodeCancelOrder));
    }

    public static CancelOrderBatchCommand decodeCancelOrderBatchInto(
            byte[] encoded, CancelOrderBatchCommand target) {
        return decodeCancelOrderBatchInto(encoded, encoded == null ? 0 : encoded.length, target);
    }

    public static CancelOrderBatchCommand decodeCancelOrderBatchInto(
            byte[] encoded, int payloadLength, CancelOrderBatchCommand target) {
        CoreGuards.rejectIf(target == null, "cancel decoder batch slot is required");
        target.clearCommandSlot();
        if (encoded == null
                || payloadLength > encoded.length
                || payloadLength < 8
                || payloadLength > MAX_BATCH_PAYLOAD_BYTES)
            throw new ProtocolException("invalid cancel batch payload");
        if (littleInt(encoded, 0) != CancelOrderBatchCommand.WIRE_VERSION)
            throw new ProtocolException("unsupported cancel batch version");
        int count = littleInt(encoded, 4);
        if (count <= 0
                || count > CancelOrderBatchCommand.MAX_ORDERS
                || payloadLength != 8 + count * 16)
            throw new ProtocolException("invalid cancel batch count or length");
        target.activeCount(count);
        try {
            for (int index = 0, offset = 8; index < count; index++, offset += 16) {
                if (littleInt(encoded, offset) != index
                        || littleInt(encoded, offset + 4) != Long.BYTES)
                    throw new ProtocolException("invalid cancel batch item frame");
                TradingCommandCodec.decodeCancelOrderInto(
                        encoded, offset + 8, Long.BYTES, target.orderSlot(index));
            }
            return target;
        } catch (IllegalArgumentException invalid) {
            target.clearCommandSlot();
            throw invalid instanceof ProtocolException
                    ? invalid
                    : new ProtocolException("invalid cancel batch item: " + invalid.getMessage());
        }
    }

    public static AmendOrderBatchCommand decodeAmendOrderBatch(byte[] encoded) {
        return decodeAmendOrderBatch(encoded, encoded == null ? 0 : encoded.length);
    }

    public static AmendOrderBatchCommand decodeAmendOrderBatch(byte[] encoded, int payloadLength) {
        return new AmendOrderBatchCommand(
                decodeCommand(
                        encoded,
                        payloadLength,
                        AmendOrderBatchCommand.MAX_ORDERS,
                        TradingCommandCodec::decodeAmendOrder));
    }

    public static AmendOrderBatchCommand decodeAmendOrderBatchInto(
            byte[] encoded, AmendOrderBatchCommand target) {
        return decodeAmendOrderBatchInto(encoded, encoded == null ? 0 : encoded.length, target);
    }

    public static AmendOrderBatchCommand decodeAmendOrderBatchInto(
            byte[] encoded, int payloadLength, AmendOrderBatchCommand target) {
        CoreGuards.rejectIf(target == null, "decoder batch slot is required");
        return decodeVariableBatchInto(
                encoded,
                payloadLength,
                target,
                AmendOrderBatchCommand.WIRE_VERSION,
                AmendOrderBatchCommand.MAX_ORDERS,
                target::clearCommandSlot,
                target::activeCount,
                (buf, off, len, dst, idx) ->
                        TradingCommandCodec.decodeAmendOrderInto(
                                buf, off, len, dst.orderSlot(idx)));
    }

    public static byte[] encodeResult(CoreOrderBatchResult result) {
        CoreGuards.rejectIf(result == null, "order batch result is required");
        return encodeResultItems(result.items());
    }

    public static byte[] encodeResultItems(List<CoreOrderBatchResult.Item> items) {
        CoreGuards.rejectIf(
                items == null || items.isEmpty() || items.size() > CoreOrderBatchResult.MAX_ITEMS,
                "invalid order batch result");
        int length = Integer.BYTES * 2;
        for (int index = 0; index < items.size(); index++) {
            CoreOrderBatchResult.Item item = items.get(index);
            CoreGuards.rejectIf(
                    item == null || item.index() != index,
                    "order batch result indexes must be contiguous");
            length =
                    Math.addExact(
                            length,
                            Math.addExact(FRAME_LENGTH_BYTES, encodedResultFrameLength(item)));
        }
        CoreGuards.rejectIf(length > MAX_BATCH_RESPONSE_BYTES, "order batch result is too large");
        LittleEndianWriter buffer = new LittleEndianWriter(new byte[length]);
        buffer.putInt(PlaceOrderBatchCommand.WIRE_VERSION).putInt(items.size());
        for (int index = 0; index < items.size(); index++) {
            int frameOffset = buffer.position;
            buffer.putInt(0);
            writeResultFrame(buffer, items.get(index));
            int end = buffer.position;
            buffer.position = frameOffset;
            buffer.putInt(end - frameOffset - FRAME_LENGTH_BYTES);
            buffer.position = end;
        }
        return buffer.bytes;
    }

    /** Borrowed only for the duration of encodeResultSource; no source references escape. */
    public interface ResultSource {
        int size();

        long orderId(int index);

        long originalOrderId(int index);

        long replacementOrderId(int index);

        ResponseStatus status(int index);

        CoreResultCode resultCode(int index);

        CoreOrderStateSource order(int index);

        int executionCount(int index);

        void writeExecutions(int index, ByteBuffer output);
    }

    public static byte[] encodeResultSource(ResultSource source) {
        int length = encodedResultSourceLength(source);
        byte[] encoded = new byte[length];
        encodeResultSourceInto(source, encoded, 0);
        return encoded;
    }

    public static int encodedResultSourceLength(ResultSource source) {
        CoreGuards.rejectIf(
                source == null
                        || source.size() <= 0
                        || source.size() > CoreOrderBatchResult.MAX_ITEMS,
                "invalid order batch result");
        int length = Integer.BYTES * 2;
        for (int index = 0; index < source.size(); index++) {
            CoreGuards.rejectIf(
                    source.orderId(index) <= 0
                            || source.originalOrderId(index) < 0
                            || source.replacementOrderId(index) < 0
                            || source.status(index) == null
                            || source.resultCode(index) == null
                            || source.executionCount(index) < 0,
                    "invalid order batch result item");
            CoreOrderStateSource order = source.order(index);
            int orderLength =
                    order == null ? 0 : CoreStateQueryCodec.encodedOrderStateLength(order);
            int frameLength =
                    Math.addExact(
                            Integer.BYTES * 5 + Long.BYTES * 3,
                            Math.addExact(
                                    orderLength,
                                    Math.multiplyExact(
                                            source.executionCount(index),
                                            RESULT_EXECUTION_LENGTH)));
            length = Math.addExact(length, Math.addExact(FRAME_LENGTH_BYTES, frameLength));
        }
        CoreGuards.rejectIf(length > MAX_BATCH_RESPONSE_BYTES, "order batch result is too large");
        return length;
    }

    public static int encodeResultSourceInto(ResultSource source, byte[] destination, int offset) {
        int length = encodedResultSourceLength(source);
        CoreGuards.rejectIf(
                destination == null || offset < 0 || offset > destination.length - length,
                "result destination is too small");
        ByteBuffer output =
                ByteBuffer.wrap(destination, offset, length).slice().order(ByteOrder.LITTLE_ENDIAN);
        output.putInt(PlaceOrderBatchCommand.WIRE_VERSION).putInt(source.size());
        for (int index = 0; index < source.size(); index++) {
            int frameOffset = output.position();
            output.putInt(0)
                    .putInt(index)
                    .putLong(source.orderId(index))
                    .putLong(source.originalOrderId(index))
                    .putLong(source.replacementOrderId(index))
                    .putInt(source.status(index).wireCode())
                    .putInt(source.resultCode(index).wireCode());
            CoreOrderStateSource order = source.order(index);
            int orderLengthOffset = output.position();
            output.putInt(0);
            if (order != null) CoreStateQueryCodec.writeOrderState(output, order);
            output.putInt(orderLengthOffset, output.position() - orderLengthOffset - Integer.BYTES);
            int count = source.executionCount(index);
            output.putInt(count);
            int bytes = Math.multiplyExact(count, RESULT_EXECUTION_LENGTH);
            int executionStart = output.position();
            int limit = output.limit();
            output.limit(Math.addExact(executionStart, bytes));
            source.writeExecutions(index, output);
            CoreGuards.rejectIf(
                    output.position() != executionStart + bytes
                            || output.limit() != executionStart + bytes,
                    "execution count differs from encoded data");
            output.limit(limit);
            output.putInt(frameOffset, output.position() - frameOffset - FRAME_LENGTH_BYTES);
        }
        CoreGuards.rejectIf(output.hasRemaining(), "batch result size changed during encoding");
        return length;
    }

    public static CoreOrderBatchResult decodeResult(byte[] encoded) {
        return decodeResult(encoded, encoded == null ? 0 : encoded.length);
    }

    public static CoreOrderBatchResult decodeResult(byte[] encoded, int length) {
        if (encoded == null
                || length > MAX_BATCH_RESPONSE_BYTES
                || length < Integer.BYTES * 2
                || length > encoded.length) {
            throw new ProtocolException("invalid order batch result payload");
        }
        ByteBuffer buffer = readable(encoded, 0, length);
        int version = buffer.getInt();
        if (version != PlaceOrderBatchCommand.WIRE_VERSION) {
            throw new ProtocolException("unsupported order batch result version: " + version);
        }
        int count = readCount(buffer, CoreOrderBatchResult.MAX_ITEMS, "result");
        List<CoreOrderBatchResult.Item> items = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            ByteBuffer frame = readFrame(buffer, "result");
            CoreOrderBatchResult.Item item = decodeResultFrame(frame);
            if (item.index() != index)
                throw new ProtocolException("order batch result indexes must be contiguous");
            items.add(item);
        }
        requireConsumed(buffer, "order batch result");
        try {
            return new CoreOrderBatchResult(items);
        } catch (IllegalArgumentException exception) {
            throw new ProtocolException(exception.getMessage());
        }
    }

    /**
     * Checks every item status and frame boundary without materializing order/fill views. Returns
     * -1 when every item applied. Nested order contents still require decodeResult.
     */
    public static int firstNonAppliedItem(CoreResponse response, int expectedCount) {
        CoreGuards.rejectIf(response == null, "batch response is required");
        byte[] encoded = response.dataUnsafe();
        int offset = response.dataOffsetUnsafe();
        int responseLength = response.dataLength();
        if (responseLength < 8 || responseLength > MAX_BATCH_RESPONSE_BYTES) {
            throw new ProtocolException("invalid order batch result payload");
        }
        ByteBuffer buffer = readable(encoded, offset, responseLength);
        if (buffer.getInt() != PlaceOrderBatchCommand.WIRE_VERSION) {
            throw new ProtocolException("unsupported order batch result version");
        }
        int count = readCount(buffer, CoreOrderBatchResult.MAX_ITEMS, "result");
        if (count != expectedCount)
            throw new ProtocolException("order batch result count mismatch");
        int firstRejected = -1;
        for (int index = 0; index < count; index++) {
            requireRemaining(buffer, Integer.BYTES, "result frame");
            int frameLength = buffer.getInt();
            if (frameLength < 44 || frameLength > buffer.remaining()) {
                throw new ProtocolException("invalid order batch result frame length");
            }
            int start = buffer.position();
            if (buffer.getInt(start) != index) {
                throw new ProtocolException("order batch result indexes must be contiguous");
            }
            int status = buffer.getInt(start + 28);
            if (status != ResponseStatus.APPLIED.wireCode() && firstRejected < 0)
                firstRejected = index;
            int orderLength = buffer.getInt(start + 36);
            if (orderLength < 0 || orderLength > frameLength - 44) {
                throw new ProtocolException("invalid result order length");
            }
            int executions = buffer.getInt(start + 40 + orderLength);
            if (executions < 0
                    || executions > 100_000
                    || (long) executions * RESULT_EXECUTION_LENGTH
                            != frameLength - 44 - orderLength) {
                throw new ProtocolException("invalid result execution count");
            }
            buffer.position(start + frameLength);
        }
        requireConsumed(buffer, "order batch result");
        return firstRejected;
    }

    private static <T> byte[] encodeCommand(
            List<T> commands, ToIntFunction<T> size, BiConsumer<ByteBuffer, T> encoder) {
        CoreGuards.rejectIf(
                commands == null || commands.isEmpty(), "order batch must not be empty");
        int length = Integer.BYTES * 2;
        for (T command : commands) {
            CoreGuards.rejectIf(command == null, "order batch item is required");
            length = Math.addExact(length, Integer.BYTES * 2 + size.applyAsInt(command));
        }
        CoreGuards.rejectIf(length > MAX_BATCH_PAYLOAD_BYTES, "order batch payload is too large");
        ByteBuffer buffer = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(PlaceOrderBatchCommand.WIRE_VERSION).putInt(commands.size());
        for (int index = 0; index < commands.size(); index++) {
            T command = commands.get(index);
            buffer.putInt(index).putInt(size.applyAsInt(command));
            encoder.accept(buffer, command);
        }
        return buffer.array();
    }

    @FunctionalInterface
    private interface FrameDecoder<T> {
        T decode(byte[] bytes, int offset, int length);
    }

    @SuppressWarnings("unchecked")
    private static <T> List<T> decodeCommand(
            byte[] encoded, int payloadLength, int maxItems, FrameDecoder<T> decoder) {
        if (encoded == null
                || payloadLength > encoded.length
                || payloadLength > MAX_BATCH_PAYLOAD_BYTES
                || payloadLength < Integer.BYTES * 2) {
            throw new ProtocolException("invalid order batch payload");
        }
        ByteBuffer buffer = readable(encoded, 0, payloadLength);
        int version = buffer.getInt();
        if (version != PlaceOrderBatchCommand.WIRE_VERSION) {
            throw new ProtocolException("unsupported order batch version: " + version);
        }
        int count = readCount(buffer, maxItems, "command");
        T[] items = (T[]) new Object[count];
        for (int index = 0; index < count; index++) {
            int itemIndex = readInt(buffer, "command item index");
            if (itemIndex != index)
                throw new ProtocolException("order batch indexes must be contiguous");
            int length = readLength(buffer, "command item length");
            if (length == 0 || length > buffer.remaining()) {
                throw new ProtocolException("invalid command item length: " + length);
            }
            try {
                items[index] = decoder.decode(encoded, buffer.position(), length);
                buffer.position(buffer.position() + length);
            } catch (IllegalArgumentException exception) {
                throw new ProtocolException("invalid order batch item: " + exception.getMessage());
            }
        }
        requireConsumed(buffer, "order batch");
        return new DecodedItems<>(items);
    }

    /** 仅持有本次解码产生、从不向外暴露的数组。 */
    private static final class DecodedItems<T> extends java.util.AbstractList<T>
            implements java.util.RandomAccess {
        private final T[] items;

        private DecodedItems(T[] items) {
            this.items = items;
        }

        @Override
        public T get(int index) {
            return items[java.util.Objects.checkIndex(index, items.length)];
        }

        @Override
        public int size() {
            return items.length;
        }
    }

    private static int encodedResultFrameLength(CoreOrderBatchResult.Item item) {
        int orderLength =
                item.order() == null
                        ? 0
                        : CoreStateQueryCodec.encodedOrderStateLength(item.order());
        return Integer.BYTES
                + Long.BYTES * 3
                + Integer.BYTES * 3
                + orderLength
                + Math.addExact(
                        Integer.BYTES,
                        Math.multiplyExact(item.executions().size(), RESULT_EXECUTION_LENGTH));
    }

    private static void writeResultFrame(
            LittleEndianWriter buffer, CoreOrderBatchResult.Item item) {
        int orderLength =
                item.order() == null
                        ? 0
                        : CoreStateQueryCodec.encodedOrderStateLength(item.order());
        buffer.putInt(item.index())
                .putLong(item.orderId())
                .putLong(item.originalOrderId())
                .putLong(item.replacementOrderId())
                .putInt(item.status().wireCode())
                .putInt(item.resultCode().wireCode())
                .putInt(orderLength);
        if (item.order() != null) {
            ByteBuffer output =
                    ByteBuffer.wrap(buffer.bytes, buffer.position, orderLength)
                            .order(ByteOrder.LITTLE_ENDIAN);
            CoreStateQueryCodec.writeOrderState(output, item.order());
            buffer.position += orderLength;
        }
        buffer.putInt(item.executions().size());
        for (CoreExecutionView execution : item.executions()) {
            buffer.putLong(execution.takerOrderId())
                    .putLong(execution.makerOrderId())
                    .putLong(execution.takerUserId())
                    .putLong(execution.makerUserId())
                    .putLong(execution.priceTicks())
                    .putLong(execution.quantitySteps());
        }
    }

    /** Allocation-free writer wrapper; the returned byte array is the protocol frame itself. */
    private static final class LittleEndianWriter {
        private final byte[] bytes;
        private int position;

        private LittleEndianWriter(byte[] bytes) {
            this.bytes = bytes;
        }

        private LittleEndianWriter putInt(int value) {
            bytes[position++] = (byte) value;
            bytes[position++] = (byte) (value >>> 8);
            bytes[position++] = (byte) (value >>> 16);
            bytes[position++] = (byte) (value >>> 24);
            return this;
        }

        private LittleEndianWriter putLong(long value) {
            putInt((int) value);
            putInt((int) (value >>> 32));
            return this;
        }
    }

    private static CoreOrderBatchResult.Item decodeResultFrame(ByteBuffer buffer) {
        requireRemaining(buffer, Integer.BYTES + Long.BYTES * 3 + Integer.BYTES * 3, "result item");
        int index = buffer.getInt();
        long orderId = buffer.getLong();
        long originalOrderId = buffer.getLong();
        long replacementOrderId = buffer.getLong();
        ResponseStatus status = ResponseStatus.fromWireCode(buffer.getInt());
        CoreResultCode resultCode = CoreResultCode.fromWireCode(buffer.getInt());
        int orderLength = readLength(buffer, "result order");
        if (orderLength > buffer.remaining() - Integer.BYTES) {
            throw new ProtocolException("invalid result order length: " + orderLength);
        }
        CoreOrderStateView order =
                orderLength == 0
                        ? null
                        : CoreStateQueryCodec.decodeOrderState(
                                buffer.array(),
                                buffer.arrayOffset() + buffer.position(),
                                orderLength);
        buffer.position(buffer.position() + orderLength);
        requireRemaining(buffer, Integer.BYTES, "result executions");
        int executionCount = buffer.getInt();
        if (executionCount < 0
                || executionCount > 100_000
                || (long) executionCount * RESULT_EXECUTION_LENGTH != buffer.remaining()) {
            throw new ProtocolException("invalid result execution count: " + executionCount);
        }
        List<CoreExecutionView> executions;
        if (executionCount == 0) {
            executions = List.of();
        } else {
            executions = new ArrayList<>(executionCount);
            for (int item = 0; item < executionCount; item++) {
                executions.add(
                        new CoreExecutionView(
                                buffer.getLong(),
                                buffer.getLong(),
                                buffer.getLong(),
                                buffer.getLong(),
                                buffer.getLong(),
                                buffer.getLong()));
            }
        }
        requireConsumed(buffer, "result item");
        try {
            return new CoreOrderBatchResult.Item(
                    index,
                    orderId,
                    originalOrderId,
                    replacementOrderId,
                    status,
                    resultCode,
                    order,
                    executions);
        } catch (IllegalArgumentException exception) {
            throw new ProtocolException(exception.getMessage());
        }
    }

    private static ByteBuffer readable(byte[] encoded, int offset, int length) {
        return ByteBuffer.wrap(encoded, offset, length).slice().order(ByteOrder.LITTLE_ENDIAN);
    }

    private static int readCount(ByteBuffer buffer, int maximum, String kind) {
        int count = readInt(buffer, kind + " count");
        if (count <= 0 || count > maximum) {
            throw new ProtocolException("invalid order batch " + kind + " count: " + count);
        }
        return count;
    }

    private static ByteBuffer readFrame(ByteBuffer buffer, String kind) {
        int length = readLength(buffer, kind + " length");
        if (length == 0 || length > buffer.remaining()) {
            throw new ProtocolException("invalid " + kind + " length: " + length);
        }
        ByteBuffer frame = buffer.slice(buffer.position(), length).order(ByteOrder.LITTLE_ENDIAN);
        buffer.position(buffer.position() + length);
        return frame;
    }

    private static int readLength(ByteBuffer buffer, String kind) {
        int length = readInt(buffer, kind);
        if (length < 0) throw new ProtocolException("negative " + kind + ": " + length);
        return length;
    }

    private static int readInt(ByteBuffer buffer, String kind) {
        requireRemaining(buffer, Integer.BYTES, kind);
        return buffer.getInt();
    }

    private static void requireRemaining(ByteBuffer buffer, int length, String kind) {
        if (length < 0 || buffer.remaining() < length)
            throw new ProtocolException("truncated " + kind);
    }

    private static void requireConsumed(ByteBuffer buffer, String kind) {
        if (buffer.hasRemaining()) throw new ProtocolException("trailing " + kind + " bytes");
    }
}
