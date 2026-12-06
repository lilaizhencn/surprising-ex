package com.surprising.aeron.protocol;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.WireCodec.*;
import java.util.*;

public final class CoreAlgoOrderCodec {
    private static final int VERSION = 5;
    private static final int COMMAND_VERSION = 6;
    private static final int MAX_TEXT_BYTES = 256;

    private CoreAlgoOrderCodec() {}

    public static byte[] encodeCommand(CoreAlgoOrderCommand command) {
        Writer w = new Writer(128).intValue(COMMAND_VERSION);
        switch (command) {
            case CoreAlgoOrderCommand.Create v -> {
                w.intValue(1)
                        .longValue(v.algoOrderId())
                        .text(v.clientAlgoOrderId(), MAX_TEXT_BYTES, true)
                        .text(v.instrumentId(), MAX_TEXT_BYTES, true)
                        .intValue(v.algoTypeCode())
                        .intValue(v.side().wireCode())
                        .longValue(v.priceTicks())
                        .longValue(v.quantitySteps())
                        .longValue(v.childQuantitySteps());
                if (v.algoTypeCode() != CoreAlgoOrderCommand.ICEBERG_TYPE_CODE)
                    w.longValue(v.intervalSeconds());
                w.longValue(v.durationSeconds())
                        .intValue(v.marginMode().wireCode())
                        .intValue(v.positionSide().wireCode())
                        .bool(v.reduceOnly());
                if (v.algoTypeCode() != CoreAlgoOrderCommand.TWAP_TYPE_CODE)
                    w.intValue(v.timeInForce().wireCode());
                w.longValue(v.startAtEpochMillis());
            }
            case CoreAlgoOrderCommand.Update v ->
                    w.intValue(2)
                            .longValue(v.algoOrderId())
                            .longValue(v.expectedRevision())
                            .intValue(v.statusCode())
                            .longValue(v.currentOrderId())
                            .text(v.rejectReason(), MAX_TEXT_BYTES, true)
                            .longValue(v.nextSliceAtEpochMillis())
                            .longValue(v.updatedAtEpochMillis())
                            .longValue(v.appendedChildOrderId());
        }
        return w.toByteArray();
    }

    public static CoreAlgoOrderCommand decodeCommand(byte[] payload) {
        Reader r = new Reader(payload);
        r.version(COMMAND_VERSION);
        CoreAlgoOrderCommand value =
                switch (r.intValue()) {
                    case 1 -> {
                        long id = r.longValue();
                        String clientId = r.text(MAX_TEXT_BYTES, true),
                                instrumentId = r.text(MAX_TEXT_BYTES, true);
                        int type = r.intValue();
                        CoreOrderSide side = CoreOrderSide.fromWireCode(r.intValue());
                        long price = r.longValue(), qty = r.longValue(), childQty = r.longValue();
                        long interval =
                                type == CoreAlgoOrderCommand.ICEBERG_TYPE_CODE ? 0 : r.longValue();
                        yield new CoreAlgoOrderCommand.Create(
                                id,
                                clientId,
                                instrumentId,
                                type,
                                side,
                                price,
                                qty,
                                childQty,
                                interval,
                                r.longValue(),
                                CoreMarginMode.fromWireCode(r.intValue()),
                                CorePositionSide.fromWireCode(r.intValue()),
                                r.booleanValue(),
                                type == CoreAlgoOrderCommand.TWAP_TYPE_CODE
                                        ? CoreTimeInForce.IOC
                                        : CoreTimeInForce.fromWireCode(r.intValue()),
                                r.longValue());
                    }
                    case 2 ->
                            new CoreAlgoOrderCommand.Update(
                                    r.longValue(),
                                    r.longValue(),
                                    r.intValue(),
                                    r.longValue(),
                                    r.text(MAX_TEXT_BYTES, true),
                                    r.longValue(),
                                    r.longValue(),
                                    r.longValue());
                    default -> throw new ProtocolException("unsupported algo command action");
                };
        r.requireConsumed();
        return value;
    }

    public static byte[] encode(CoreAlgoOrderView value) {
        CoreGuards.rejectIf(value == null, "algo order is required");
        return encodeList(List.of(value));
    }

    public static CoreAlgoOrderView decode(byte[] payload) {
        List<CoreAlgoOrderView> values = decodeList(payload);
        if (values.size() != 1) throw new ProtocolException("expected one algo order");
        return values.getFirst();
    }

    public static byte[] encodeList(List<CoreAlgoOrderView> values) {
        CoreGuards.rejectIf(values == null, "algo orders are required");
        Writer w = new Writer(8 + values.size() * 200).intValue(VERSION).intValue(values.size());
        for (CoreAlgoOrderView v : values) {
            CoreGuards.rejectIf(v == null, "algo order is required");
            w.longValue(v.algoOrderId())
                    .longValue(v.userId())
                    .text(v.clientAlgoOrderId(), MAX_TEXT_BYTES, true)
                    .text(v.instrumentId(), MAX_TEXT_BYTES, true)
                    .intValue(v.algoTypeCode())
                    .intValue(v.side().wireCode())
                    .longValue(v.priceTicks())
                    .longValue(v.quantitySteps())
                    .longValue(v.childQuantitySteps());
            if (v.algoTypeCode() != CoreAlgoOrderCommand.ICEBERG_TYPE_CODE)
                w.longValue(v.intervalSeconds());
            w.longValue(v.durationSeconds())
                    .intValue(v.marginMode().wireCode())
                    .intValue(v.positionSide().wireCode())
                    .bool(v.reduceOnly());
            if (v.algoTypeCode() != CoreAlgoOrderCommand.TWAP_TYPE_CODE)
                w.intValue(v.timeInForce().wireCode());
            w.intValue(v.statusCode())
                    .longValue(v.currentOrderId())
                    .text(v.rejectReason(), MAX_TEXT_BYTES, true)
                    .longValue(v.startAtEpochMillis())
                    .longValue(v.nextSliceAtEpochMillis())
                    .longValue(v.createdAtEpochMillis())
                    .longValue(v.updatedAtEpochMillis())
                    .longValue(v.revision())
                    .intValue(v.childOrderIds().size());
            for (Long childOrderId : v.childOrderIds()) w.longValue(childOrderId);
            w.longValue(v.executedQuantitySteps())
                    .longValue(v.activeQuantitySteps())
                    .intValue(v.activeChildOrderCount())
                    .longValue(v.pendingClosedChildId());
        }
        return w.toByteArray();
    }

    public static List<CoreAlgoOrderView> decodeList(byte[] payload) {
        Reader r = new Reader(payload);
        r.version(VERSION);
        int count = r.count("algo", 1_000_000);
        List<CoreAlgoOrderView> values = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            long id = r.longValue(), userId = r.longValue();
            String clientId = r.text(MAX_TEXT_BYTES, true),
                    instrumentId = r.text(MAX_TEXT_BYTES, true);
            int type = r.intValue();
            CoreOrderSide side = CoreOrderSide.fromWireCode(r.intValue());
            long price = r.longValue(), qty = r.longValue(), childQty = r.longValue();
            long interval = type == CoreAlgoOrderCommand.ICEBERG_TYPE_CODE ? 0 : r.longValue();
            long duration = r.longValue();
            CoreMarginMode margin = CoreMarginMode.fromWireCode(r.intValue());
            CorePositionSide position = CorePositionSide.fromWireCode(r.intValue());
            boolean reduce = r.booleanValue();
            CoreTimeInForce tif =
                    type == CoreAlgoOrderCommand.TWAP_TYPE_CODE
                            ? CoreTimeInForce.IOC
                            : CoreTimeInForce.fromWireCode(r.intValue());
            int status = r.intValue();
            long current = r.longValue();
            String reason = r.text(MAX_TEXT_BYTES, true);
            long start = r.longValue(),
                    next = r.longValue(),
                    created = r.longValue(),
                    updated = r.longValue(),
                    revision = r.longValue();
            int childCount = r.count("child", 1_000_000);
            List<Long> children = new ArrayList<>(childCount);
            for (int c = 0; c < childCount; c++) children.add(r.longValue());
            values.add(
                    new CoreAlgoOrderView(
                            id,
                            userId,
                            clientId,
                            instrumentId,
                            type,
                            side,
                            price,
                            qty,
                            childQty,
                            interval,
                            duration,
                            margin,
                            position,
                            reduce,
                            tif,
                            status,
                            current,
                            reason,
                            start,
                            next,
                            created,
                            updated,
                            revision,
                            children,
                            r.longValue(),
                            r.longValue(),
                            r.intValue(),
                            r.longValue()));
        }
        r.requireConsumed();
        return List.copyOf(values);
    }

    public static byte[] encodeQuery(
            long userId, long algoOrderId, String instrumentId, long dueAtEpochMillis, int limit) {
        return new Writer(64)
                .longValue(userId)
                .longValue(algoOrderId)
                .text(Objects.requireNonNullElse(instrumentId, ""), MAX_TEXT_BYTES, true)
                .longValue(dueAtEpochMillis)
                .intValue(limit)
                .toByteArray();
    }

    public static Query decodeQuery(byte[] payload) {
        Reader r = new Reader(payload);
        Query query =
                new Query(
                        r.longValue(),
                        r.longValue(),
                        r.text(MAX_TEXT_BYTES, true),
                        r.longValue(),
                        r.intValue());
        r.requireConsumed();
        return query;
    }

    public record Query(
            long userId, long algoOrderId, String instrumentId, long dueAtEpochMillis, int limit) {
        public Query {
            if (userId < 0 || algoOrderId < 0 || dueAtEpochMillis < 0 || limit < 1 || limit > 1000)
                throw new IllegalArgumentException("invalid algo query");
        }
    }
}
