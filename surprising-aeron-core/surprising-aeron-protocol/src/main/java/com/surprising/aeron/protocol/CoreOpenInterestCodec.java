package com.surprising.aeron.protocol;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public final class CoreOpenInterestCodec {
    private CoreOpenInterestCodec() {}

    public static byte[] encode(List<CoreOpenInterestView> values) {
        CoreGuards.rejectIf(values == null, "open interest values are required");
        int size = Integer.BYTES;
        for (CoreOpenInterestView value : values) {
            size =
                    Math.addExact(
                            size,
                            Math.addExact(
                                    Integer.BYTES
                                            + CoreStateQueryCodec.utf8Length(value.instrumentId()),
                                    Long.BYTES * 2));
        }
        ByteBuffer buffer = ByteBuffer.allocate(size);
        buffer.putInt(values.size());
        for (CoreOpenInterestView value : values) {
            buffer.putInt(CoreStateQueryCodec.utf8Length(value.instrumentId()));
            CoreStateQueryCodec.writeUtf8Bytes(buffer, value.instrumentId());
            buffer.putLong(value.longQuantitySteps()).putLong(value.shortQuantitySteps());
        }
        return buffer.array();
    }

    public static List<CoreOpenInterestView> decode(byte[] payload) {
        try {
            byte[] source = payload == null ? new byte[0] : payload;
            ByteBuffer buffer = ByteBuffer.wrap(source);
            int count = buffer.getInt();
            if (count < 0 || count > 1_000_000)
                throw new ProtocolException("invalid open interest count");
            List<CoreOpenInterestView> values = new ArrayList<>(count);
            for (int index = 0; index < count; index++) {
                int length = buffer.getInt();
                if (length < 1 || length > 64 || length > buffer.remaining() - Long.BYTES * 2) {
                    throw new ProtocolException("invalid open interest instrumentId");
                }
                String instrumentId =
                        new String(source, buffer.position(), length, StandardCharsets.UTF_8);
                buffer.position(buffer.position() + length);
                values.add(
                        new CoreOpenInterestView(instrumentId, buffer.getLong(), buffer.getLong()));
            }
            if (buffer.hasRemaining()) throw new ProtocolException("trailing open interest bytes");
            return List.copyOf(values);
        } catch (java.nio.BufferUnderflowException | IllegalArgumentException exception) {
            if (exception instanceof ProtocolException protocolException) throw protocolException;
            throw new ProtocolException("invalid open interest payload: " + exception.getMessage());
        }
    }
}
