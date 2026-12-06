package com.surprising.aeron.protocol;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class CoreProtocol {
    public static final int MAGIC = 0x53584558;
    public static final int SCHEMA_VERSION = 17;
    public static final int HEADER_LENGTH = 72;
    public static final int RESPONSE_FIXED_PAYLOAD_LENGTH = 32;

    private CoreProtocol() {}

    public static byte[] responsePayload(CoreResponse response) {
        byte[] payload = new byte[responsePayloadLength(response)];
        encodeResponsePayload(response, response.committedCoreSequence(), payload, 0);
        return payload;
    }

    static int responsePayloadLength(CoreResponse response) {
        CoreGuards.rejectIf(response == null, "core response is required");
        return Math.addExact(RESPONSE_FIXED_PAYLOAD_LENGTH, response.dataLength());
    }

    static int encodeResponsePayload(
            CoreResponse response, long committedCoreSequence, byte[] destination, int offset) {
        int length = responsePayloadLength(response);
        CoreGuards.rejectIf(
                committedCoreSequence < 0
                        || destination == null
                        || offset < 0
                        || offset > destination.length - length,
                "invalid response payload destination");
        byte[] data = response.dataUnsafe();
        int cursor = offset;
        putInt(destination, cursor, response.status().wireCode());
        cursor += Integer.BYTES;
        putInt(destination, cursor, response.commandStatus().wireCode());
        cursor += Integer.BYTES;
        putInt(destination, cursor, response.resultCode().wireCode());
        cursor += Integer.BYTES;
        putLong(destination, cursor, committedCoreSequence);
        cursor += Long.BYTES;
        putLong(destination, cursor, response.appliedCommandCount());
        cursor += Long.BYTES;
        putInt(destination, cursor, response.dataLength());
        cursor += Integer.BYTES;
        System.arraycopy(
                data, response.dataOffsetUnsafe(), destination, cursor, response.dataLength());
        return length;
    }

    static void putShort(byte[] destination, int offset, int value) {
        destination[offset] = (byte) value;
        destination[offset + 1] = (byte) (value >>> 8);
    }

    static void putInt(byte[] destination, int offset, int value) {
        destination[offset] = (byte) value;
        destination[offset + 1] = (byte) (value >>> 8);
        destination[offset + 2] = (byte) (value >>> 16);
        destination[offset + 3] = (byte) (value >>> 24);
    }

    static void putLong(byte[] destination, int offset, long value) {
        putInt(destination, offset, (int) value);
        putInt(destination, offset + Integer.BYTES, (int) (value >>> 32));
    }

    public static CoreResponse decodeResponse(byte[] payload) {
        if (payload.length < RESPONSE_FIXED_PAYLOAD_LENGTH) {
            throw new ProtocolException("response payload is shorter than fixed response");
        }
        ByteBuffer buffer = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        ResponseStatus status = ResponseStatus.fromWireCode(buffer.getInt());
        ResponseStatus commandStatus = ResponseStatus.fromWireCode(buffer.getInt());
        CoreResultCode resultCode = CoreResultCode.fromWireCode(buffer.getInt());
        long committedCoreSequence = buffer.getLong();
        long appliedCommandCount = buffer.getLong();
        int dataLength = buffer.getInt();
        if (dataLength < 0 || dataLength != buffer.remaining()) {
            throw new ProtocolException("invalid response data length: " + dataLength);
        }
        byte[] data = dataLength == 0 ? CoreResponse.EMPTY_DATA : new byte[dataLength];
        if (dataLength > 0) buffer.get(data);
        return CoreResponse.decoded(
                status,
                commandStatus,
                resultCode,
                committedCoreSequence,
                appliedCommandCount,
                data);
    }
}
