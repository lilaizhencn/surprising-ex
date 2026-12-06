package com.surprising.aeron.protocol;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** A bounded, versioned protocol separate from the replicated Core command protocol. */
public final class RealtimeFrameCodec {
    private static final int MAGIC = 0x52544d31;
    private static final ProductLine[] PRODUCTS = ProductLine.values();
    private static final RealtimeFrame.Kind[] KINDS = RealtimeFrame.Kind.values();
    public static final int MAX_FRAME_BYTES = 1_048_576;

    private RealtimeFrameCodec() {}

    public static byte[] encodeOrder(
            CoreOrderStateView order, long sequence, int ordinal, long timestamp, long snapshotId) {
        int payloadLength = CoreStateQueryCodec.encodedOrderStateLength(order);
        CoreGuards.rejectIf(
                order.productLine() == null
                        || order.userId() < 0
                        || sequence < 0
                        || ordinal < 0
                        || timestamp < 0
                        || snapshotId < 0,
                "invalid realtime frame");
        String entityId = Long.toString(order.orderId());
        int symbolLength = CoreStateQueryCodec.utf8Length(order.instrumentId());
        int length =
                Math.addExact(64, Math.addExact(payloadLength, symbolLength + entityId.length()));
        CoreGuards.rejectIf(length > MAX_FRAME_BYTES, "realtime frame too large");
        ByteBuffer output = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
        output.putInt(MAGIC)
                .putInt(1)
                .putInt(order.productLine().ordinal())
                .putInt(RealtimeFrame.Kind.ORDER.ordinal());
        output.putLong(order.userId())
                .putLong(sequence)
                .putInt(ordinal)
                .putLong(timestamp)
                .putLong(snapshotId);
        CoreStateQueryCodec.putText(output, order.instrumentId(), false);
        CoreStateQueryCodec.putText(output, entityId, false);
        output.putInt(payloadLength);
        CoreStateQueryCodec.writeOrderState(output, order);
        return output.array();
    }

    public static byte[] encode(RealtimeFrame frame) {
        return encode(
                frame.productLine(),
                frame.kind(),
                frame.userId(),
                frame.sequence(),
                frame.ordinal(),
                frame.timestamp(),
                frame.snapshotId(),
                frame.instrumentId(),
                frame.entityId(),
                frame.payloadUnsafe());
    }

    public static byte[] encode(
            ProductLine productLine,
            RealtimeFrame.Kind kind,
            long userId,
            long sequence,
            int ordinal,
            long timestamp,
            long snapshotId,
            String symbolValue,
            String entityId,
            byte[] payload) {
        int length =
                validatedLength(
                        productLine,
                        kind,
                        userId,
                        sequence,
                        ordinal,
                        timestamp,
                        snapshotId,
                        symbolValue,
                        entityId,
                        payload);
        ByteBuffer b = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
        writeFrame(
                b,
                productLine,
                kind,
                userId,
                sequence,
                ordinal,
                timestamp,
                snapshotId,
                symbolValue,
                entityId,
                payload);
        return b.array();
    }

    public static int encodedLength(RealtimeFrame frame) {
        return validatedLength(
                frame.productLine(),
                frame.kind(),
                frame.userId(),
                frame.sequence(),
                frame.ordinal(),
                frame.timestamp(),
                frame.snapshotId(),
                frame.instrumentId(),
                frame.entityId(),
                frame.payloadUnsafe());
    }

    /**
     * Encodes {@code frame} into {@code target} starting at its current position and returns the
     * encoded byte length. The caller must ensure {@code target} has at least {@link
     * #encodedLength(RealtimeFrame)} remaining bytes.
     */
    public static int encode(RealtimeFrame frame, ByteBuffer target) {
        int length = encodedLength(frame);
        CoreGuards.rejectIf(
                target == null || target.remaining() < length, "target buffer too small");
        ByteOrder previousOrder = target.order();
        target.order(ByteOrder.LITTLE_ENDIAN);
        try {
            writeFrame(
                    target,
                    frame.productLine(),
                    frame.kind(),
                    frame.userId(),
                    frame.sequence(),
                    frame.ordinal(),
                    frame.timestamp(),
                    frame.snapshotId(),
                    frame.instrumentId(),
                    frame.entityId(),
                    frame.payloadUnsafe());
        } finally {
            target.order(previousOrder);
        }
        return length;
    }

    private static int validatedLength(
            ProductLine productLine,
            RealtimeFrame.Kind kind,
            long userId,
            long sequence,
            int ordinal,
            long timestamp,
            long snapshotId,
            String symbolValue,
            String entityId,
            byte[] payload) {
        CoreGuards.rejectIf(
                productLine == null
                        || kind == null
                        || userId < 0
                        || sequence < 0
                        || ordinal < 0
                        || timestamp < 0
                        || snapshotId < 0
                        || symbolValue == null
                        || entityId == null
                        || payload == null,
                "invalid realtime frame");
        int symbolLength = CoreStateQueryCodec.utf8Length(symbolValue);
        int entityLength = CoreStateQueryCodec.utf8Length(entityId);
        int length =
                Math.addExact(
                        64,
                        Math.addExact(symbolLength, Math.addExact(entityLength, payload.length)));
        CoreGuards.rejectIf(
                symbolLength > 128 || entityLength > 256 || length > MAX_FRAME_BYTES,
                "realtime frame too large");
        return length;
    }

    private static ByteBuffer beginFrame(
            ProductLine productLine,
            RealtimeFrame.Kind kind,
            long userId,
            long sequence,
            int ordinal,
            long timestamp,
            long snapshotId,
            String symbolValue,
            String entityId,
            int payloadLength) {
        int len =
                Math.addExact(
                        64,
                        Math.addExact(
                                CoreStateQueryCodec.utf8Length(symbolValue),
                                Math.addExact(
                                        CoreStateQueryCodec.utf8Length(entityId), payloadLength)));
        ByteBuffer b = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN);
        writeHeader(
                b,
                productLine,
                kind,
                userId,
                sequence,
                ordinal,
                timestamp,
                snapshotId,
                symbolValue,
                entityId);
        return b.putInt(payloadLength);
    }

    private static void writeHeader(
            ByteBuffer b,
            ProductLine productLine,
            RealtimeFrame.Kind kind,
            long userId,
            long sequence,
            int ordinal,
            long timestamp,
            long snapshotId,
            String symbolValue,
            String entityId) {
        b.putInt(MAGIC)
                .putInt(1)
                .putInt(productLine.ordinal())
                .putInt(kind.ordinal())
                .putLong(userId)
                .putLong(sequence)
                .putInt(ordinal)
                .putLong(timestamp)
                .putLong(snapshotId);
        CoreStateQueryCodec.putText(b, symbolValue, true, 128);
        CoreStateQueryCodec.putText(b, entityId, true, 256);
    }

    private static void writeFrame(
            ByteBuffer b,
            ProductLine productLine,
            RealtimeFrame.Kind kind,
            long userId,
            long sequence,
            int ordinal,
            long timestamp,
            long snapshotId,
            String symbolValue,
            String entityId,
            byte[] payload) {
        writeHeader(
                b,
                productLine,
                kind,
                userId,
                sequence,
                ordinal,
                timestamp,
                snapshotId,
                symbolValue,
                entityId);
        b.putInt(payload.length).put(payload);
    }

    public static byte[] encodeLongPayload(
            ProductLine productLine,
            RealtimeFrame.Kind kind,
            long userId,
            long sequence,
            int ordinal,
            long timestamp,
            long snapshotId,
            String symbolValue,
            String entityId,
            long value) {
        return beginFrame(
                        productLine,
                        kind,
                        userId,
                        sequence,
                        ordinal,
                        timestamp,
                        snapshotId,
                        symbolValue,
                        entityId,
                        Long.BYTES)
                .putLong(value)
                .array();
    }

    public static byte[] encodeTradePayload(
            ProductLine productLine,
            long sequence,
            int ordinal,
            long timestamp,
            long snapshotId,
            String symbolValue,
            String entityId,
            long price,
            long quantity,
            long matcherSequence,
            byte takerSideOrdinal) {
        return beginFrame(
                        productLine,
                        RealtimeFrame.Kind.TRADE,
                        0L,
                        sequence,
                        ordinal,
                        timestamp,
                        snapshotId,
                        symbolValue,
                        entityId,
                        25)
                .putLong(price)
                .putLong(quantity)
                .putLong(matcherSequence)
                .put(takerSideOrdinal)
                .array();
    }

    public static byte[] encodeExecutionPayload(
            ProductLine productLine,
            long userId,
            long sequence,
            int ordinal,
            long timestamp,
            long snapshotId,
            String symbolValue,
            String entityId,
            long orderId,
            long price,
            long quantity,
            byte sideOrdinal,
            boolean maker) {
        return beginFrame(
                        productLine,
                        RealtimeFrame.Kind.EXECUTION,
                        userId,
                        sequence,
                        ordinal,
                        timestamp,
                        snapshotId,
                        symbolValue,
                        entityId,
                        26)
                .putLong(orderId)
                .putLong(price)
                .putLong(quantity)
                .put(sideOrdinal)
                .put((byte) (maker ? 1 : 0))
                .array();
    }

    public static byte[] encodeRiskPayload(
            ProductLine productLine,
            long userId,
            long sequence,
            int ordinal,
            long timestamp,
            long snapshotId,
            String symbolValue,
            String entityId,
            long priceSequence,
            long equity,
            long unrealizedPnl,
            long maintenanceMargin,
            long marginRatioPpm,
            byte positionSideOrdinal,
            byte statusOrdinal) {
        return beginFrame(
                        productLine,
                        RealtimeFrame.Kind.RISK,
                        userId,
                        sequence,
                        ordinal,
                        timestamp,
                        snapshotId,
                        symbolValue,
                        entityId,
                        42)
                .putLong(priceSequence)
                .putLong(equity)
                .putLong(unrealizedPnl)
                .putLong(maintenanceMargin)
                .putLong(marginRatioPpm)
                .put(positionSideOrdinal)
                .put(statusOrdinal)
                .array();
    }

    public static RealtimeFrame decode(byte[] bytes) {
        CoreGuards.rejectIf(bytes == null, "invalid realtime frame size");
        return decode(ByteBuffer.wrap(bytes));
    }

    public static RealtimeFrame decode(ByteBuffer bytes) {
        CoreGuards.rejectIf(
                bytes == null || bytes.remaining() < 64 || bytes.remaining() > MAX_FRAME_BYTES,
                "invalid realtime frame size");
        try {
            ByteBuffer b = bytes.slice().order(ByteOrder.LITTLE_ENDIAN);
            CoreGuards.rejectIf(b.getInt() != MAGIC, "realtime protocol mismatch");
            int version = b.getInt();
            CoreGuards.rejectIf(version != 1, "realtime protocol mismatch");
            int product = b.getInt(), kind = b.getInt();
            CoreGuards.rejectIf(
                    product < 0 || product >= PRODUCTS.length || kind < 0 || kind >= KINDS.length,
                    "invalid realtime identity");
            long user = b.getLong(), sequence = b.getLong();
            int ordinal = b.getInt();
            long time = b.getLong(), snapshot = b.getLong();
            String instrumentId = text(b, 128);
            String entity = text(b, 256);
            byte[] payload = get(b, MAX_FRAME_BYTES);
            CoreGuards.rejectIf(b.hasRemaining(), "trailing realtime bytes");
            return new RealtimeFrame(
                    PRODUCTS[product],
                    KINDS[kind],
                    user,
                    sequence,
                    ordinal,
                    time,
                    snapshot,
                    instrumentId,
                    entity,
                    payload);
        } catch (java.nio.BufferUnderflowException e) {
            throw new IllegalArgumentException("truncated realtime frame", e);
        }
    }

    private static String text(ByteBuffer b, int max) {
        int n = fieldLength(b, max);
        if (b.hasArray()) {
            String value =
                    new String(
                            b.array(), b.arrayOffset() + b.position(), n, StandardCharsets.UTF_8);
            b.position(b.position() + n);
            return value;
        }
        // Direct/read-only transport buffers expose no array. Only the small text field is copied.
        byte[] value = new byte[n];
        b.get(value);
        return new String(value, StandardCharsets.UTF_8);
    }

    private static byte[] get(ByteBuffer b, int max) {
        int n = fieldLength(b, max);
        byte[] value = new byte[n];
        b.get(value);
        return value;
    }

    private static int fieldLength(ByteBuffer b, int max) {
        int n = b.getInt();
        CoreGuards.rejectIf(n < 0 || n > max || n > b.remaining(), "invalid realtime field size");
        return n;
    }
}
