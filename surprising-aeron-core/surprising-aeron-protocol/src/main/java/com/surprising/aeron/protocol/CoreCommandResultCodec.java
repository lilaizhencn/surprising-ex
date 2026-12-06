package com.surprising.aeron.protocol;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

public final class CoreCommandResultCodec {
    private static final int VERSION = 5;
    private static final int EXECUTION_LENGTH = Long.BYTES * 6;
    private static final int MAX_ITEMS = 100_000;

    private CoreCommandResultCodec() {}

    public static byte[] encode(CoreCommandResultView result) {
        CoreGuards.rejectIf(result == null, "command result is required");
        return encode(result.orders(), result.executions());
    }

    public static byte[] encode(
            List<? extends CoreOrderStateSource> orders, List<CoreExecutionView> executions) {
        int length = encodedLength(orders, executions);
        byte[] result = new byte[length];
        encodeInto(orders, executions, result, 0);
        return result;
    }

    public static int encodedLength(
            List<? extends CoreOrderStateSource> orders, List<CoreExecutionView> executions) {
        CoreGuards.rejectIf(
                orders == null || executions == null, "command result fields are required");
        CoreGuards.rejectIf(
                orders.size() > MAX_ITEMS || executions.size() > MAX_ITEMS,
                "command result is too large");
        int ordersLength = Integer.BYTES * 2;
        for (CoreOrderStateSource order : orders) {
            ordersLength =
                    Math.addExact(ordersLength, CoreStateQueryCodec.encodedOrderStateLength(order));
        }
        int length = Math.addExact(Integer.BYTES * 2, ordersLength);
        length = Math.addExact(length, Integer.BYTES);
        return Math.addExact(length, Math.multiplyExact(executions.size(), EXECUTION_LENGTH));
    }

    public static int encodeInto(
            List<? extends CoreOrderStateSource> orders,
            List<CoreExecutionView> executions,
            byte[] destination,
            int offset) {
        CoreGuards.rejectIf(
                destination == null || offset < 0, "command result fields are required");
        int length = encodedLength(orders, executions);
        CoreGuards.rejectIf(
                offset > destination.length - length, "command result destination is too small");
        int ordersLength = Integer.BYTES * 2;
        for (CoreOrderStateSource order : orders)
            ordersLength =
                    Math.addExact(ordersLength, CoreStateQueryCodec.encodedOrderStateLength(order));
        ByteBuffer b =
                ByteBuffer.wrap(destination, offset, length)
                        .slice()
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(VERSION)
                        .putInt(ordersLength)
                        .putInt(1)
                        .putInt(orders.size());
        orders.forEach(order -> CoreStateQueryCodec.writeOrderState(b, order));
        b.putInt(executions.size());
        executions.forEach(e ->
                b.putLong(e.takerOrderId())
                        .putLong(e.makerOrderId())
                        .putLong(e.takerUserId())
                        .putLong(e.makerUserId())
                        .putLong(e.priceTicks())
                        .putLong(e.quantitySteps()));
        return length;
    }

    public static byte[] encodeSingleOrder(CoreOrderStateSource order) {
        byte[] result = new byte[encodedSingleOrderLength(order)];
        encodeSingleOrderInto(order, result, 0);
        return result;
    }

    public static int encodedSingleOrderLength(CoreOrderStateSource order) {
        CoreGuards.rejectIf(order == null, "command result order is required");
        return Math.addExact(Integer.BYTES * 5, CoreStateQueryCodec.encodedOrderStateLength(order));
    }

    public static int encodeSingleOrderInto(
            CoreOrderStateSource order, byte[] destination, int offset) {
        CoreGuards.rejectIf(
                order == null || destination == null || offset < 0,
                "command result fields are required");
        int length = encodedSingleOrderLength(order);
        CoreGuards.rejectIf(
                offset > destination.length - length, "command result destination is too small");
        return encodeSingleOrderInto(order, ByteBuffer.wrap(destination, offset, length));
    }

    public static int encodeSingleOrderInto(CoreOrderStateSource order, ByteBuffer buffer) {
        int length = encodedSingleOrderLength(order);
        CoreGuards.rejectIf(
                buffer == null || buffer.isReadOnly() || buffer.remaining() < length,
                "command result destination is too small or not writable");
        int ordersLength =
                Math.addExact(
                        Integer.BYTES * 2, CoreStateQueryCodec.encodedOrderStateLength(order));
        buffer.order(ByteOrder.LITTLE_ENDIAN)
                .putInt(VERSION)
                .putInt(ordersLength)
                .putInt(1)
                .putInt(1);
        CoreStateQueryCodec.writeOrderState(buffer, order);
        buffer.putInt(0);
        return length;
    }

    public static CoreCommandResultView decode(byte[] encoded) {
        if (encoded == null) throw new ProtocolException("command result is required");
        ByteBuffer buffer = ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN);
        requireRemaining(buffer, Integer.BYTES);
        int version = buffer.getInt();
        if (version != VERSION)
            throw new ProtocolException("unsupported Core protocol version: " + version);
        requireRemaining(buffer, Integer.BYTES);
        int ordersLength = buffer.getInt();
        if (ordersLength < 0 || ordersLength > buffer.remaining() - Integer.BYTES) {
            throw new ProtocolException("invalid command result orders length: " + ordersLength);
        }
        List<CoreOrderStateView> orderViews =
                CoreStateQueryCodec.decodeOpenOrdersList(encoded, buffer.position(), ordersLength);
        buffer.position(buffer.position() + ordersLength);
        requireRemaining(buffer, Integer.BYTES);
        int executionCount = buffer.getInt();
        if (executionCount < 0
                || executionCount > MAX_ITEMS
                || (long) executionCount * EXECUTION_LENGTH != buffer.remaining()) {
            throw new ProtocolException(
                    "invalid command result execution count: " + executionCount);
        }
        java.util.ArrayList<CoreExecutionView> executions =
                new java.util.ArrayList<>(executionCount);
        for (int index = 0; index < executionCount; index++) {
            executions.add(
                    new CoreExecutionView(
                            buffer.getLong(),
                            buffer.getLong(),
                            buffer.getLong(),
                            buffer.getLong(),
                            buffer.getLong(),
                            buffer.getLong()));
        }
        return new CoreCommandResultView(orderViews, executions);
    }

    private static void requireRemaining(ByteBuffer buffer, int length) {
        if (buffer.remaining() < length) throw new ProtocolException("truncated command result");
    }
}
