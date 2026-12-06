package com.surprising.aeron.protocol;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.WireCodec.*;
import java.util.*;

public final class CoreTriggerOrderCodec {
    private static final int VERSION = 1;
    private static final int QUERY_VERSION = 3;
    private static final int STATE_VERSION = 4;
    private static final int PLACEMENT_VERSION = 5;
    private static final int MAX_TEXT_BYTES = 128;
    private static final CoreTriggerOrderType[] TYPES = CoreTriggerOrderType.values();
    private static final CoreTriggerCondition[] CONDITIONS = CoreTriggerCondition.values();
    private static final CoreTriggerOrderStatus[] STATUSES = CoreTriggerOrderStatus.values();
    private static final CoreTriggerPriceSource[] PRICE_SOURCES = CoreTriggerPriceSource.values();

    private CoreTriggerOrderCodec() {}

    public static byte[] encodePlacement(PlaceTriggerOrderCommand command) {
        Writer w = new Writer(128);
        writePlacement(w, command);
        return w.toByteArray();
    }

    public static PlaceTriggerOrderCommand decodePlacement(byte[] encoded) {
        return readPlacement(new Reader(encoded));
    }

    public static byte[] encodePlacementList(List<PlaceTriggerOrderCommand> values) {
        Writer w = new Writer(8 + values.size() * 140).intValue(VERSION).intValue(values.size());
        for (var v : values) {
            byte[] slice = encodePlacement(v);
            w.intValue(slice.length).bytes(slice);
        }
        return w.toByteArray();
    }

    public static List<PlaceTriggerOrderCommand> decodePlacementList(byte[] encoded) {
        Reader r = new Reader(encoded);
        r.version(VERSION);
        int count = r.count("trigger", 1001);
        List<PlaceTriggerOrderCommand> result = new ArrayList<>(count);
        for (int i = 0; i < count; i++) result.add(readPlacement(r.slice(1_000_000)));
        r.requireConsumed();
        return List.copyOf(result);
    }

    private static void writePlacement(Writer w, PlaceTriggerOrderCommand v) {
        w.intValue(PLACEMENT_VERSION)
                .longValue(v.triggerOrderId())
                .text(v.clientTriggerOrderId(), MAX_TEXT_BYTES, true)
                .text(v.ocoGroupId(), MAX_TEXT_BYTES, true)
                .text(v.instrumentId(), MAX_TEXT_BYTES, true)
                .intValue(v.side().wireCode())
                .intValue(v.triggerType().ordinal())
                .intValue(v.triggerCondition().ordinal())
                .longValue(v.triggerPriceTicks())
                .longValue(v.activationPriceTicks())
                .longValue(v.callbackRatePpm())
                .intValue(v.orderType().wireCode())
                .intValue(v.timeInForce().wireCode())
                .longValue(v.priceTicks())
                .longValue(v.quantitySteps())
                .intValue(v.marginMode().wireCode())
                .intValue(v.positionSide().wireCode())
                .longValue(v.expiresAtEpochMillis())
                .intValue(v.priceSource().ordinal());
    }

    private static PlaceTriggerOrderCommand readPlacement(Reader r) {
        r.version(PLACEMENT_VERSION);
        var result =
                new PlaceTriggerOrderCommand(
                        r.positiveLong("triggerOrderId"),
                        r.text(MAX_TEXT_BYTES, true),
                        r.text(MAX_TEXT_BYTES, true),
                        r.text(MAX_TEXT_BYTES, true),
                        CoreOrderSide.fromWireCode(r.intValue()),
                        TYPES[r.enumIndex(TYPES.length)],
                        CONDITIONS[r.enumIndex(CONDITIONS.length)],
                        r.nonNegativeLong("triggerPrice"),
                        r.nonNegativeLong("activationPrice"),
                        r.nonNegativeLong("callbackRate"),
                        CoreOrderType.fromWireCode(r.intValue()),
                        CoreTimeInForce.fromWireCode(r.intValue()),
                        r.nonNegativeLong("price"),
                        r.positiveLong("quantity"),
                        CoreMarginMode.fromWireCode(r.intValue()),
                        CorePositionSide.fromWireCode(r.intValue()),
                        r.nonNegativeLong("expiresAt"),
                        PRICE_SOURCES[r.enumIndex(PRICE_SOURCES.length)]);
        r.requireConsumed();
        return result;
    }

    public static byte[] encodeState(CoreTriggerOrderStateView s) {
        Writer w = new Writer(encodedStateLength(s));
        writeState(w, s);
        return w.toByteArray();
    }

    private static void writeState(Writer w, CoreTriggerOrderStateView s) {
        w.intValue(STATE_VERSION)
                .longValue(s.triggerOrderId())
                .intValue(ProductLineWireCode.encode(s.productLine()))
                .longValue(s.userId())
                .text(s.clientTriggerOrderId(), MAX_TEXT_BYTES, true)
                .text(s.ocoGroupId(), MAX_TEXT_BYTES, true)
                .text(s.instrumentId(), MAX_TEXT_BYTES, true)
                .intValue(s.side().wireCode())
                .intValue(s.triggerType().ordinal())
                .intValue(s.triggerCondition().ordinal())
                .longValue(s.triggerPriceTicks())
                .longValue(s.activationPriceTicks())
                .longValue(s.callbackRatePpm())
                .longValue(s.highestPriceTicks())
                .longValue(s.lowestPriceTicks())
                .longValue(s.activatedAtEpochMillis())
                .intValue(s.orderType().wireCode())
                .intValue(s.timeInForce().wireCode())
                .longValue(s.priceTicks())
                .longValue(s.quantitySteps())
                .intValue(s.marginMode().wireCode())
                .intValue(s.positionSide().wireCode())
                .intValue(s.status().ordinal())
                .longValue(s.placedOrderId())
                .longValue(s.triggerSequence())
                .longValue(s.triggeredPriceTicks())
                .text(s.rejectReason(), MAX_TEXT_BYTES, true)
                .longValue(s.expiresAtEpochMillis())
                .longValue(s.triggeredAtEpochMillis())
                .longValue(s.createdAtEpochMillis())
                .longValue(s.updatedAtEpochMillis())
                .longValue(s.revision())
                .intValue(s.priceSource().ordinal());
    }

    public static int encodedStateLength(CoreTriggerOrderStateView s) {
        CoreGuards.rejectIf(s == null, "trigger state is required");
        return Math.toIntExact(
                Integer.BYTES * 11L
                        + Long.BYTES * 18L
                        + textLength(s.clientTriggerOrderId())
                        + textLength(s.ocoGroupId())
                        + textLength(s.instrumentId())
                        + textLength(s.rejectReason()));
    }

    private static int textLength(String value) {
        CoreGuards.rejectIf(value == null, "trigger text is required");
        int bytes = CoreStateQueryCodec.utf8Length(value);
        CoreGuards.rejectIf(bytes > MAX_TEXT_BYTES, "trigger text too long");
        return Math.addExact(Integer.BYTES, bytes);
    }

    public static CoreTriggerOrderStateView decodeState(byte[] encoded) {
        return decodeState(new Reader(encoded));
    }

    private static CoreTriggerOrderStateView decodeState(Reader r) {
        r.version(STATE_VERSION);
        var result =
                new CoreTriggerOrderStateView(
                        r.positiveLong("triggerOrderId"),
                        ProductLineWireCode.decode(r.intValue()),
                        r.positiveLong("userId"),
                        r.text(MAX_TEXT_BYTES, true),
                        r.text(MAX_TEXT_BYTES, true),
                        r.text(MAX_TEXT_BYTES, true),
                        CoreOrderSide.fromWireCode(r.intValue()),
                        TYPES[r.enumIndex(TYPES.length)],
                        CONDITIONS[r.enumIndex(CONDITIONS.length)],
                        r.nonNegativeLong("v"),
                        r.nonNegativeLong("v"),
                        r.nonNegativeLong("v"),
                        r.nonNegativeLong("v"),
                        r.nonNegativeLong("v"),
                        r.nonNegativeLong("v"),
                        CoreOrderType.fromWireCode(r.intValue()),
                        CoreTimeInForce.fromWireCode(r.intValue()),
                        r.nonNegativeLong("v"),
                        r.positiveLong("v"),
                        CoreMarginMode.fromWireCode(r.intValue()),
                        CorePositionSide.fromWireCode(r.intValue()),
                        STATUSES[r.enumIndex(STATUSES.length)],
                        r.nonNegativeLong("v"),
                        r.nonNegativeLong("v"),
                        r.nonNegativeLong("v"),
                        r.text(MAX_TEXT_BYTES, true),
                        r.nonNegativeLong("v"),
                        r.nonNegativeLong("v"),
                        r.nonNegativeLong("v"),
                        r.nonNegativeLong("v"),
                        r.nonNegativeLong("v"),
                        PRICE_SOURCES[r.enumIndex(PRICE_SOURCES.length)]);
        r.requireConsumed();
        return result;
    }

    public static byte[] encodeList(List<CoreTriggerOrderStateView> values) {
        Writer w = new Writer(8 + values.size() * 200).intValue(VERSION).intValue(values.size());
        for (CoreTriggerOrderStateView v : values) {
            byte[] slice = encodeState(v);
            w.intValue(slice.length).bytes(slice);
        }
        return w.toByteArray();
    }

    public static List<CoreTriggerOrderStateView> decodeList(byte[] encoded) {
        Reader r = new Reader(encoded);
        r.version(VERSION);
        int count = r.count("trigger", 1001);
        List<CoreTriggerOrderStateView> result = new ArrayList<>(count);
        for (int i = 0; i < count; i++) result.add(decodeState(r.slice(1_000_000)));
        r.requireConsumed();
        return List.copyOf(result);
    }

    public static byte[] encodeQuery(CoreTriggerOrderQuery q) {
        return new Writer(64)
                .intValue(QUERY_VERSION)
                .longValue(q.triggerOrderId())
                .text(q.instrumentId(), MAX_TEXT_BYTES, true)
                .longValue(q.beforeTriggerOrderId())
                .intValue(q.limit())
                .intValue(q.status() == null ? 0 : q.status().ordinal() + 1)
                .longValue(q.expiresBeforeEpochMillis())
                .toByteArray();
    }

    public static CoreTriggerOrderQuery decodeQuery(byte[] encoded) {
        Reader r = new Reader(encoded);
        r.version(QUERY_VERSION);
        long id = r.nonNegativeLong("id");
        String inst = r.text(MAX_TEXT_BYTES, true);
        long before = r.nonNegativeLong("before");
        int limit = r.intValue();
        int statusCode = r.intValue();
        if (statusCode < 0 || statusCode > STATUSES.length)
            throw new ProtocolException("invalid trigger status");
        CoreTriggerOrderStatus status = statusCode == 0 ? null : STATUSES[statusCode - 1];
        CoreTriggerOrderQuery result =
                new CoreTriggerOrderQuery(
                        id, inst, before, limit, status, r.nonNegativeLong("exp"));
        r.requireConsumed();
        return result;
    }

    public static byte[] encodeId(long triggerOrderId) {
        return new Writer(12).intValue(VERSION).longValue(triggerOrderId).toByteArray();
    }

    public static long decodeId(byte[] encoded) {
        Reader r = new Reader(encoded);
        r.version(VERSION);
        long value = r.positiveLong("id");
        r.requireConsumed();
        return value;
    }

    public static byte[] encodeClaim(
            long triggerOrderId,
            long triggerSequence,
            long triggeredPriceTicks,
            long triggeredAtEpochMillis) {
        return new Writer(36)
                .intValue(VERSION)
                .longValue(triggerOrderId)
                .longValue(triggerSequence)
                .longValue(triggeredPriceTicks)
                .longValue(triggeredAtEpochMillis)
                .toByteArray();
    }

    public static long[] decodeClaim(byte[] encoded) {
        Reader r = new Reader(encoded);
        r.version(VERSION);
        long[] res = {
            r.positiveLong("v"), r.positiveLong("v"), r.positiveLong("v"), r.positiveLong("v")
        };
        r.requireConsumed();
        return res;
    }

    public static byte[] encodeExecute(
            long triggerOrderId,
            long triggerSequence,
            long triggeredPriceTicks,
            long triggeredAtEpochMillis) {
        return encodeClaim(
                triggerOrderId, triggerSequence, triggeredPriceTicks, triggeredAtEpochMillis);
    }

    public static long[] decodeExecute(byte[] encoded) {
        return decodeClaim(encoded);
    }

    public static byte[] encodeComplete(
            long triggerOrderId,
            boolean success,
            long placedOrderId,
            String rejectReason,
            long completedAtEpochMillis) {
        return new Writer(64)
                .intValue(VERSION)
                .longValue(triggerOrderId)
                .bool(success)
                .longValue(placedOrderId)
                .text(Objects.requireNonNullElse(rejectReason, ""), MAX_TEXT_BYTES, true)
                .longValue(completedAtEpochMillis)
                .toByteArray();
    }

    public static long[] decodeComplete(byte[] encoded) {
        Reader r = new Reader(encoded);
        r.version(VERSION);
        long id = r.positiveLong("v"),
                success = r.byteValue() == 1 ? 1 : 0,
                placed = r.nonNegativeLong("v");
        r.text(MAX_TEXT_BYTES, true);
        long completed = r.nonNegativeLong("v");
        r.requireConsumed();
        return new long[] {id, success, placed, completed};
    }

    public static byte[] encodeTrailing(
            long triggerOrderId,
            long highestPriceTicks,
            long lowestPriceTicks,
            long activatedAtEpochMillis) {
        return encodeClaim(
                triggerOrderId, highestPriceTicks, lowestPriceTicks, activatedAtEpochMillis);
    }

    public static long[] decodeTrailing(byte[] encoded) {
        Reader r = new Reader(encoded);
        r.version(VERSION);
        long[] res = {
            r.positiveLong("v"),
            r.nonNegativeLong("v"),
            r.nonNegativeLong("v"),
            r.nonNegativeLong("v")
        };
        r.requireConsumed();
        return res;
    }

    public static byte[] encodeLifecycle(long triggerOrderId, long timestampEpochMillis) {
        return new Writer(20)
                .intValue(VERSION)
                .longValue(triggerOrderId)
                .longValue(timestampEpochMillis)
                .toByteArray();
    }

    public static long[] decodeLifecycle(byte[] encoded) {
        Reader r = new Reader(encoded);
        r.version(VERSION);
        long[] res = {r.positiveLong("v"), r.positiveLong("v")};
        r.requireConsumed();
        return res;
    }
}
