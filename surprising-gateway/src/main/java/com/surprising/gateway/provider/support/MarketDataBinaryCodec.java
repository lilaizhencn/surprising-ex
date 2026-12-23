package com.surprising.gateway.provider.support;

import com.surprising.candlestick.api.model.CandlestickApiModels.*;
import com.surprising.candlestick.provider.service.RecentTradeQueryService.RecentTrade;
import com.surprising.product.api.ProductLine;
import com.surprising.websocket.api.model.SubscriptionTopic;
import com.surprising.websocket.api.model.WsApiModels.*;
import com.surprising.websocket.provider.model.WsProviderModels.DepthUpdate;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufOutputStream;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import tools.jackson.databind.ObjectMapper;

/**
 * SMDB v1（Surprising Market Data Binary v1）紧凑小端二进制编解码器。
 *
 * <p>零三方依赖，与 Web（TypeScript DataView）和 Flutter（Dart ByteData）严格字节对齐：
 * <ul>
 *   <li>Header: {@code 'S','M',0x00,0x01} + {@code msgType(1B)}
 *   <li>{@code 0x01}: K 线历史列表（REST {@code /candles} 与 Valkey 缓存共用）
 *   <li>{@code 0x02}: 单根最新 K 线（REST {@code /candles/latest}）
 *   <li>{@code 0x03}: 最近公开成交列表（REST {@code /trades/recent}）
 *   <li>{@code 0x10}: WebSocket 公共行情二进制帧（{@code BinaryWebSocketFrame}）
 * </ul>
 */
public final class MarketDataBinaryCodec {
    public static final byte MAGIC_0 = 'S';
    public static final byte MAGIC_1 = 'M';
    public static final byte VERSION_MAJOR = 0;
    public static final byte VERSION_MINOR = 1;

    public static final byte MSG_CANDLES_LIST = 0x01;
    public static final byte MSG_CANDLE_SINGLE = 0x02;
    public static final byte MSG_RECENT_TRADES = 0x03;
    public static final byte MSG_WS_EVENT = 0x10;

    public static final byte WS_CH_CANDLES = 1;
    public static final byte WS_CH_TRADES = 2;
    public static final byte WS_CH_DEPTH = 3;
    public static final byte WS_CH_BOOK_TICKER = 4;
    public static final byte WS_CH_INDEX = 5;
    public static final byte WS_CH_MARK = 6;
    public static final byte WS_CH_FUNDING = 7;
    public static final byte WS_CH_OPEN_INTEREST = 8;
    public static final byte WS_CH_MARKET_LIST = 9;

    private MarketDataBinaryCodec() {}

    public static boolean isSmdb(byte[] bytes) {
        return bytes != null
                && bytes.length >= 5
                && bytes[0] == MAGIC_0
                && bytes[1] == MAGIC_1
                && bytes[2] == VERSION_MAJOR
                && bytes[3] == VERSION_MINOR;
    }

    public static byte[] encodeCandlesResponse(CandleQueryResponse response) {
        return encodeCandlesList(
                response.instrumentId(), response.period(), response.limit(), response.candles());
    }

    public static byte[] encodeCandlesList(
            String instrumentId, String period, int limit, List<CandleResponse> candles) {
        int count = candles == null ? 0 : candles.size();
        ByteBuf buf = ByteBufAllocator.DEFAULT.buffer(64 + count * 74);
        try {
            writeHeader(buf, MSG_CANDLES_LIST);
            writeString(buf, instrumentId);
            writeString(buf, period);
            buf.writeIntLE(limit);
            buf.writeIntLE(count);
            if (candles != null) {
                for (CandleResponse c : candles) {
                    writeCandleFields(buf, c);
                }
            }
            return toByteArray(buf);
        } finally {
            buf.release();
        }
    }

    public static CandleQueryResponse decodeCandlesResponse(byte[] bytes) {
        if (!isSmdb(bytes) || bytes[4] != MSG_CANDLES_LIST) {
            throw new IllegalArgumentException("Not a valid SMDB v1 candles list payload");
        }
        ByteBuffer b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        b.position(5);
        String instrumentId = readString(b);
        String period = readString(b);
        int limit = b.getInt();
        int count = b.getInt();
        List<CandleResponse> candles = count == 0 ? List.of() : new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            candles.add(readCandleFields(b, instrumentId, period));
        }
        return new CandleQueryResponse(instrumentId, period, limit, candles);
    }

    public static byte[] encodeSingleCandle(CandleResponse candle) {
        ByteBuf buf = ByteBufAllocator.DEFAULT.buffer(128);
        try {
            writeHeader(buf, MSG_CANDLE_SINGLE);
            writeString(buf, candle.instrumentId());
            writeString(buf, candle.period());
            writeCandleFields(buf, candle);
            return toByteArray(buf);
        } finally {
            buf.release();
        }
    }

    public static byte[] encodeRecentTrades(List<RecentTrade> trades) {
        int count = trades == null ? 0 : trades.size();
        ByteBuf buf = ByteBufAllocator.DEFAULT.buffer(32 + count * 96);
        try {
            writeHeader(buf, MSG_RECENT_TRADES);
            buf.writeIntLE(count);
            if (trades != null) {
                for (RecentTrade t : trades) {
                    writeString(buf, t.tradeId());
                    buf.writeLongLE(t.sequence());
                    writeString(buf, t.instrumentId());
                    buf.writeByte("SELL".equalsIgnoreCase(t.side()) ? 1 : 0);
                    buf.writeDoubleLE(toDouble(t.price()));
                    buf.writeDoubleLE(toDouble(t.quantity()));
                    buf.writeLongLE(t.quantitySteps());
                    buf.writeLongLE(t.eventTime() == null ? 0L : t.eventTime().toEpochMilli());
                }
            }
            return toByteArray(buf);
        } finally {
            buf.release();
        }
    }

    /** 编码 WebSocket 深度更新（纯二进制，每档 24 字节，零 JSON）。调用方负责 release 返回的 ByteBuf。 */
    public static ByteBuf encodeWsDepth(
            SubscriptionTopic topic,
            String version,
            String entityId,
            DepthUpdate update,
            Instant eventTime) {
        int bidsSize = update.bids() == null ? 0 : update.bids().size();
        int asksSize = update.asks() == null ? 0 : update.asks().size();
        ByteBuf buf = ByteBufAllocator.DEFAULT.buffer(96 + (bidsSize + asksSize) * 24);
        try {
            writeWsHeader(buf, WS_CH_DEPTH, topic, eventTime);
            writeString(buf, version);
            writeString(buf, entityId);
            buf.writeByte("DELTA".equalsIgnoreCase(update.updateType()) ? 1 : 0);
            buf.writeLongLE(parseLongSafe(update.sequence(), 0L));
            buf.writeLongLE(parseLongSafe(update.previousSequence(), -1L));
            buf.writeIntLE(update.depth());
            buf.writeIntLE(bidsSize);
            if (update.bids() != null) {
                for (DepthUpdate.Level lvl : update.bids()) {
                    buf.writeLongLE(lvl.priceTicks());
                    buf.writeLongLE(lvl.quantitySteps());
                    buf.writeLongLE(lvl.orderCount());
                }
            }
            buf.writeIntLE(asksSize);
            if (update.asks() != null) {
                for (DepthUpdate.Level lvl : update.asks()) {
                    buf.writeLongLE(lvl.priceTicks());
                    buf.writeLongLE(lvl.quantitySteps());
                    buf.writeLongLE(lvl.orderCount());
                }
            }
            return buf;
        } catch (Throwable failure) {
            buf.release();
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("Failed to encode binary depth frame", failure);
        }
    }

    /** 编码 WebSocket 公共行情事件为 SMDB v1 纯二进制帧（BinaryWebSocketFrame）。调用方负责 release。 */
    @SuppressWarnings("unchecked")
    public static ByteBuf encodeWsPublicEvent(
            SubscriptionTopic topic,
            Object payload,
            Instant eventTime,
            ObjectMapper objectMapper) {
        byte chCode = channelCode(topic.channel());
        ByteBuf buf = ByteBufAllocator.DEFAULT.buffer(192);
        try {
            writeWsHeader(buf, chCode, topic, eventTime);
            if (chCode == WS_CH_CANDLES
                    && payload
                            instanceof
                            com.surprising.websocket.provider.service.RealtimeWebSocketDispatcher
                                            .VersionedEvent
                                    ve) {
                writeString(buf, ve.version());
                writeString(buf, ve.entityId());
                String rawJson =
                        ve.value() instanceof tools.jackson.databind.util.RawValue rv
                                ? String.valueOf(rv.rawValue())
                                : objectMapper.writeValueAsString(ve.value());
                var node = objectMapper.readTree(rawJson);
                buf.writeLongLE(parseInstantMs(node.path("openTime").asText()));
                buf.writeLongLE(parseInstantMs(node.path("closeTime").asText()));
                buf.writeDoubleLE(node.path("openPrice").asDouble());
                buf.writeDoubleLE(node.path("highPrice").asDouble());
                buf.writeDoubleLE(node.path("lowPrice").asDouble());
                buf.writeDoubleLE(node.path("closePrice").asDouble());
                buf.writeDoubleLE(node.path("baseVolume").asDouble());
                buf.writeDoubleLE(node.path("quoteVolume").asDouble());
                buf.writeLongLE(node.path("tradeCount").asLong());
                buf.writeByte("CLOSED".equalsIgnoreCase(node.path("status").asText()) ? 1 : 0);
                long updatedMs = parseInstantMs(node.path("eventTime").asText());
                if (updatedMs == 0L) updatedMs = parseInstantMs(node.path("updatedAt").asText());
                buf.writeLongLE(updatedMs);
                return buf;
            }
            if (chCode == WS_CH_TRADES
                    && payload
                            instanceof
                            com.surprising.websocket.provider.service.RealtimeWebSocketDispatcher
                                            .VersionedEvent
                                    ve
                    && ve.value() instanceof Map<?, ?> m) {
                writeString(buf, ve.version());
                writeString(buf, ve.entityId());
                writeString(buf, stringVal(m.get("tradeId")));
                writeString(buf, stringVal(m.get("instrumentId")));
                buf.writeLongLE(longVal(m.get("priceTicks")));
                buf.writeLongLE(longVal(m.get("quantitySteps")));
                writeString(buf, stringVal(m.get("coreSequence")));
                buf.writeByte("SELL".equalsIgnoreCase(stringVal(m.get("side"))) ? 1 : 0);
                buf.writeLongLE(parseInstantMs(stringVal(m.get("eventTime"))));
                return buf;
            }
            if (chCode == WS_CH_BOOK_TICKER
                    && payload
                            instanceof
                            com.surprising.websocket.provider.service.RealtimeWebSocketDispatcher
                                            .VersionedEvent
                                    ve
                    && ve.value()
                            instanceof
                            com.surprising.websocket.provider.service.RealtimeWebSocketDispatcher
                                            .BookTicker
                                    bt) {
                writeString(buf, ve.version());
                writeString(buf, ve.entityId());
                writeBookLevel(buf, bt.bid());
                writeBookLevel(buf, bt.ask());
                return buf;
            }
            if (chCode == WS_CH_OPEN_INTEREST && payload instanceof Map<?, ?> m) {
                writeString(buf, stringVal(m.get("instrumentId")));
                boolean ready = "READY".equalsIgnoreCase(stringVal(m.get("status")));
                buf.writeByte(ready ? 1 : 0);
                buf.writeLongLE(ready ? parseLongSafe(stringVal(m.get("openInterestSteps")), 0L) : 0L);
                buf.writeLongLE(ready ? parseLongSafe(stringVal(m.get("sequence")), 0L) : 0L);
                return buf;
            }
            if (chCode == WS_CH_MARKET_LIST && payload instanceof Map<?, ?> m) {
                List<Map<String, String>> quotes =
                        m.get("quotes") instanceof List<?> list
                                ? (List<Map<String, String>>) list
                                : List.of();
                buf.writeIntLE(quotes.size());
                for (Map<String, String> q : quotes) {
                    writeString(buf, q.get("instrumentId"));
                    writeString(buf, q.get("price"));
                }
                return buf;
            }
            int lenIdx = buf.writerIndex();
            buf.writeIntLE(0);
            int bodyStart = buf.writerIndex();
            try (var out = new ByteBufOutputStream(buf)) {
                objectMapper.writeValue((java.io.OutputStream) out, payload);
            }
            int bodyLen = buf.writerIndex() - bodyStart;
            buf.setIntLE(lenIdx, bodyLen);
            return buf;
        } catch (Throwable failure) {
            buf.release();
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("Failed to encode binary WS market event", failure);
        }
    }

    private static void writeBookLevel(
            ByteBuf buf, com.surprising.aeron.protocol.CoreProtocolModels.CoreBookLevelView lvl) {
        if (lvl == null) {
            buf.writeByte(0);
            return;
        }
        buf.writeByte(1);
        buf.writeLongLE(lvl.priceTicks());
        buf.writeLongLE(lvl.quantitySteps());
        buf.writeLongLE(lvl.orderCount());
    }

    private static long parseInstantMs(String iso) {
        if (iso == null || iso.isEmpty()) return 0L;
        try {
            return Instant.parse(iso).toEpochMilli();
        } catch (RuntimeException ignored) {
            return 0L;
        }
    }

    private static String stringVal(Object v) {
        return v == null ? "" : v.toString();
    }

    private static long longVal(Object v) {
        if (v instanceof Number n) return n.longValue();
        return parseLongSafe(v == null ? null : v.toString(), 0L);
    }

    public static byte channelCode(WsChannel channel) {
        if (channel == null) return 0;
        return switch (channel) {
            case CANDLES -> WS_CH_CANDLES;
            case TRADES -> WS_CH_TRADES;
            case DEPTH -> WS_CH_DEPTH;
            case BOOK_TICKER -> WS_CH_BOOK_TICKER;
            case INDEX_PRICE -> WS_CH_INDEX;
            case MARK_PRICE -> WS_CH_MARK;
            case FUNDING_RATE -> WS_CH_FUNDING;
            case OPEN_INTEREST -> WS_CH_OPEN_INTEREST;
            case MARKET_LIST -> WS_CH_MARKET_LIST;
            default -> 0;
        };
    }

    private static void writeHeader(ByteBuf buf, byte msgType) {
        buf.writeByte(MAGIC_0);
        buf.writeByte(MAGIC_1);
        buf.writeByte(VERSION_MAJOR);
        buf.writeByte(VERSION_MINOR);
        buf.writeByte(msgType);
    }

    private static void writeWsHeader(
            ByteBuf buf, byte chCode, SubscriptionTopic topic, Instant eventTime) {
        writeHeader(buf, MSG_WS_EVENT);
        buf.writeByte(chCode);
        ProductLine pl = topic.productLine();
        buf.writeByte(pl == null ? 0xFF : pl.ordinal());
        writeString(buf, topic.instrumentId());
        writeString(buf, topic.period());
        buf.writeLongLE(eventTime == null ? System.currentTimeMillis() : eventTime.toEpochMilli());
    }

    private static void writeCandleFields(ByteBuf buf, CandleResponse c) {
        buf.writeLongLE(c.openTime() == null ? 0L : c.openTime().toEpochMilli());
        buf.writeLongLE(c.closeTime() == null ? 0L : c.closeTime().toEpochMilli());
        buf.writeDoubleLE(toDouble(c.openPrice()));
        buf.writeDoubleLE(toDouble(c.highPrice()));
        buf.writeDoubleLE(toDouble(c.lowPrice()));
        buf.writeDoubleLE(toDouble(c.closePrice()));
        buf.writeDoubleLE(toDouble(c.baseVolume()));
        buf.writeDoubleLE(toDouble(c.quoteVolume()));
        buf.writeLongLE(c.tradeCount());
        buf.writeByte(c.status() == CandleStatus.CLOSED ? 1 : 0);
        buf.writeLongLE(c.updatedAt() == null ? 0L : c.updatedAt().toEpochMilli());
    }

    private static CandleResponse readCandleFields(
            ByteBuffer b, String instrumentId, String period) {
        long openMs = b.getLong();
        long closeMs = b.getLong();
        BigDecimal open = BigDecimal.valueOf(b.getDouble());
        BigDecimal high = BigDecimal.valueOf(b.getDouble());
        BigDecimal low = BigDecimal.valueOf(b.getDouble());
        BigDecimal close = BigDecimal.valueOf(b.getDouble());
        BigDecimal baseVol = BigDecimal.valueOf(b.getDouble());
        BigDecimal quoteVol = BigDecimal.valueOf(b.getDouble());
        long tradeCount = b.getLong();
        CandleStatus status = b.get() == 1 ? CandleStatus.CLOSED : CandleStatus.PARTIAL;
        long updatedMs = b.getLong();
        return new CandleResponse(
                instrumentId,
                period,
                Instant.ofEpochMilli(openMs),
                Instant.ofEpochMilli(closeMs),
                open,
                high,
                low,
                close,
                baseVol,
                quoteVol,
                tradeCount,
                null,
                null,
                null,
                null,
                status,
                updatedMs == 0L ? null : Instant.ofEpochMilli(updatedMs));
    }

    private static void writeString(ByteBuf buf, String value) {
        if (value == null || value.isEmpty()) {
            buf.writeShortLE(0);
            return;
        }
        byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
        buf.writeShortLE(utf8.length);
        buf.writeBytes(utf8);
    }

    private static String readString(ByteBuffer b) {
        int len = Short.toUnsignedInt(b.getShort());
        if (len == 0) return "";
        byte[] utf8 = new byte[len];
        b.get(utf8);
        return new String(utf8, StandardCharsets.UTF_8);
    }

    private static double toDouble(BigDecimal v) {
        return v == null ? 0.0d : v.doubleValue();
    }

    private static long parseLongSafe(String s, long fallback) {
        if (s == null || s.isEmpty()) return fallback;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static byte[] toByteArray(ByteBuf buf) {
        byte[] out = new byte[buf.readableBytes()];
        buf.readBytes(out);
        return out;
    }
}
