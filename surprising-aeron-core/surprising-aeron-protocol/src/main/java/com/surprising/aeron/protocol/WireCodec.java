package com.surprising.aeron.protocol;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** 包内共享的零依赖小端序二进制读写器，收敛各 Codec 重复的边界校验与编解码逻辑。 */
final class WireCodec {
    private WireCodec() {}

    static final class Writer {
        private byte[] output;
        private int offset;

        Writer() {
            this(128);
        }

        Writer(int capacity) {
            CoreGuards.rejectIf(capacity < 0, "writer capacity must not be negative");
            this.output = new byte[capacity];
        }

        Writer byteValue(int value) {
            ensure(1);
            output[offset++] = (byte) value;
            return this;
        }

        Writer bool(boolean value) {
            return byteValue(value ? 1 : 0);
        }

        Writer intValue(int value) {
            ensure(Integer.BYTES);
            output[offset++] = (byte) value;
            output[offset++] = (byte) (value >>> 8);
            output[offset++] = (byte) (value >>> 16);
            output[offset++] = (byte) (value >>> 24);
            return this;
        }

        Writer longValue(long value) {
            ensure(Long.BYTES);
            for (int shift = 0; shift < Long.SIZE; shift += Byte.SIZE)
                output[offset++] = (byte) (value >>> shift);
            return this;
        }

        Writer bytes(byte[] raw) {
            ensure(raw.length);
            System.arraycopy(raw, 0, output, offset, raw.length);
            offset += raw.length;
            return this;
        }

        Writer text(String value, int maxBytes, boolean allowEmpty) {
            if (value == null) {
                CoreGuards.rejectIf(!allowEmpty, "text is required");
                return intValue(0);
            }
            int len = CoreStateQueryCodec.utf8Length(value);
            CoreGuards.rejectIf((!allowEmpty && len == 0) || len > maxBytes, "invalid text length");
            intValue(len);
            if (len > 0) writeUtf8(value, len);
            return this;
        }

        Writer text(String value) {
            return text(value, 64, false);
        }

        Writer optionalText(String value) {
            return text(value, 64, true);
        }

        Writer shortText(String value) {
            byte[] raw = value.getBytes(StandardCharsets.UTF_8);
            ensure(Short.BYTES + raw.length);
            output[offset++] = (byte) raw.length;
            output[offset++] = (byte) (raw.length >>> 8);
            System.arraycopy(raw, 0, output, offset, raw.length);
            offset += raw.length;
            return this;
        }

        byte[] toByteArray() {
            return offset == output.length ? output : Arrays.copyOf(output, offset);
        }

        private void writeUtf8(String value, int byteLength) {
            ensure(byteLength);
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c < 0x80) {
                    output[offset++] = (byte) c;
                } else if (c < 0x800) {
                    output[offset++] = (byte) (0xc0 | c >>> 6);
                    output[offset++] = (byte) (0x80 | c & 0x3f);
                } else if (Character.isHighSurrogate(c)
                        && i + 1 < value.length()
                        && Character.isLowSurrogate(value.charAt(i + 1))) {
                    int cp = Character.toCodePoint(c, value.charAt(++i));
                    output[offset++] = (byte) (0xf0 | cp >>> 18);
                    output[offset++] = (byte) (0x80 | cp >>> 12 & 0x3f);
                    output[offset++] = (byte) (0x80 | cp >>> 6 & 0x3f);
                    output[offset++] = (byte) (0x80 | cp & 0x3f);
                } else if (Character.isSurrogate(c)) {
                    output[offset++] = (byte) '?';
                } else {
                    output[offset++] = (byte) (0xe0 | c >>> 12);
                    output[offset++] = (byte) (0x80 | c >>> 6 & 0x3f);
                    output[offset++] = (byte) (0x80 | c & 0x3f);
                }
            }
        }

        private void ensure(int additional) {
            int required = Math.addExact(offset, additional);
            if (required <= output.length) return;
            int doubled =
                    output.length <= Integer.MAX_VALUE / 2 ? output.length * 2 : Integer.MAX_VALUE;
            output = Arrays.copyOf(output, Math.max(required, doubled));
        }
    }

    static final class Reader {
        private final byte[] input;
        private final int limit;
        private int offset;

        Reader(byte[] input) {
            this(input, 0, input == null ? 0 : input.length);
        }

        Reader(byte[] input, int offset, int length) {
            if (input == null) throw new ProtocolException("payload is required");
            if (offset < 0 || length < 0 || offset > input.length - length) {
                throw new ProtocolException("invalid payload range");
            }
            this.input = input;
            this.offset = offset;
            this.limit = offset + length;
        }

        void version(int expected) {
            int version = intValue();
            if (version != expected)
                throw new ProtocolException("unsupported codec version: " + version);
        }

        int byteValue() {
            require(1);
            return Byte.toUnsignedInt(input[offset++]);
        }

        int intValue() {
            require(Integer.BYTES);
            int v =
                    Byte.toUnsignedInt(input[offset++])
                            | (Byte.toUnsignedInt(input[offset++]) << 8)
                            | (Byte.toUnsignedInt(input[offset++]) << 16)
                            | (Byte.toUnsignedInt(input[offset++]) << 24);
            return v;
        }

        long longValue() {
            require(Long.BYTES);
            long v = 0;
            for (int shift = 0; shift < Long.SIZE; shift += Byte.SIZE) {
                v |= (long) Byte.toUnsignedInt(input[offset++]) << shift;
            }
            return v;
        }

        long positiveLong(String field) {
            long v = longValue();
            if (v <= 0) throw new ProtocolException(field + " must be positive");
            return v;
        }

        long nonNegativeLong(String field) {
            long v = longValue();
            if (v < 0) throw new ProtocolException(field + " must not be negative");
            return v;
        }

        long nonZeroLong(String field) {
            long v = longValue();
            if (v == 0) throw new ProtocolException(field + " must be non-zero");
            return v;
        }

        int count(String field) {
            return count(field, limit);
        }

        int count(String field, int max) {
            int v = intValue();
            if (v < 0 || v > max) throw new ProtocolException("invalid " + field + " count: " + v);
            return v;
        }

        int enumIndex(int max) {
            int v = intValue();
            if (v < 0 || v >= max) throw new ProtocolException("invalid enum code: " + v);
            return v;
        }

        String text() {
            return text(64, false);
        }

        String optionalText() {
            return text(64, true);
        }

        String shortText() {
            require(Short.BYTES);
            int len =
                    Byte.toUnsignedInt(input[offset++])
                            | (Byte.toUnsignedInt(input[offset++]) << 8);
            if (len == 0) throw new ProtocolException("short text is empty");
            require(len);
            String value = new String(input, offset, len, StandardCharsets.UTF_8);
            offset += len;
            return value;
        }

        String text(int maxBytes, boolean allowEmpty) {
            int len = intValue();
            if (len < 0 || (!allowEmpty && len == 0) || len > maxBytes) {
                throw new ProtocolException("invalid text length: " + len);
            }
            if (len == 0) return "";
            require(len);
            String value = new String(input, offset, len, StandardCharsets.UTF_8);
            offset += len;
            return value;
        }

        boolean booleanValue() {
            int v = byteValue();
            if (v != 0 && v != 1) throw new ProtocolException("invalid boolean: " + v);
            return v == 1;
        }

        Reader slice(int maxSize) {
            int size = intValue();
            if (size < 0 || size > maxSize)
                throw new ProtocolException("invalid slice length: " + size);
            require(size);
            Reader child = new Reader(input, offset, size);
            offset += size;
            return child;
        }

        void requireConsumed() {
            if (offset != limit) throw new ProtocolException("trailing payload bytes");
        }

        int position() {
            return offset;
        }

        void skip(int length) {
            offset += length;
        }

        void require(int length) {
            if (length < 0 || offset > limit - length)
                throw new ProtocolException("truncated payload");
        }
    }
}
