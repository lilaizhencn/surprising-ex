package com.surprising.aeron.protocol;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.WireCodec.*;
import com.surprising.product.api.ProductLine;
import java.util.*;

public final class CoreStateQueryCodec {
    private static final int VERSION = 6;
    private static final int MAX_TEXT_BYTES = 64;

    private CoreStateQueryCodec() {}

    public static byte[] encodeStateHash(long stateHash) {
        Writer writer = new Writer(Long.BYTES);
        writer.longValue(stateHash);
        return writer.toByteArray();
    }

    public static long decodeStateHash(byte[] encoded) {
        Reader reader = new Reader(encoded);
        long stateHash = reader.longValue();
        reader.requireConsumed();
        return stateHash;
    }

    public static byte[] encodeClientOrderStateQuery(String clientOrderId) {
        Writer writer = new Writer(textLength(clientOrderId));
        writer.text(clientOrderId);
        return writer.toByteArray();
    }

    public static String decodeClientOrderStateQuery(byte[] encoded) {
        Reader reader = new Reader(encoded);
        String clientOrderId = reader.text();
        reader.requireConsumed();
        return clientOrderId;
    }

    public static byte[] encodeFundingProgressQuery(String instrumentId) {
        Writer writer = new Writer(textLength(instrumentId));
        writer.text(instrumentId);
        return writer.toByteArray();
    }

    public static String decodeFundingProgressQuery(byte[] encoded) {
        Reader reader = new Reader(encoded);
        String instrumentId = reader.text();
        reader.requireConsumed();
        return instrumentId;
    }

    public static byte[] encodeSettlementProgressQuery(String instrumentId) {
        return encodeFundingProgressQuery(instrumentId);
    }

    public static String decodeSettlementProgressQuery(byte[] encoded) {
        return decodeFundingProgressQuery(encoded);
    }

    public static byte[] encodeCommandResultQuery(UUID commandId) {
        CoreGuards.rejectIf(commandId == null, "commandId is required");
        Writer writer = new Writer(Long.BYTES * 2);
        writer.longValue(commandId.getMostSignificantBits());
        writer.longValue(commandId.getLeastSignificantBits());
        return writer.toByteArray();
    }

    public static UUID decodeCommandResultQuery(byte[] encoded) {
        Reader reader = new Reader(encoded);
        UUID commandId = new UUID(reader.longValue(), reader.longValue());
        reader.requireConsumed();
        return commandId;
    }

    public static byte[] encodeTreasuryState(List<CoreTreasuryAssetView> assets) {
        Writer writer = new Writer();
        writer.intValue(2);
        writer.intValue(assets.size());
        assets.forEach(asset -> {
            writer.text(asset.asset());
            writer.longValue(asset.feeBalanceUnits());
            writer.longValue(asset.insuranceBalanceUnits());
            writer.longValue(asset.insuranceDeficitUnits());
            writer.longValue(asset.liquidationFeeBalanceUnits());
            writer.longValue(asset.fundingResidualBalanceUnits());
            writer.longValue(asset.roundingResidualBalanceUnits());
            writer.longValue(asset.clearingPnlBalanceUnits());
        });
        return writer.toByteArray();
    }

    public static List<CoreTreasuryAssetView> decodeTreasuryState(byte[] encoded) {
        Reader reader = new Reader(encoded);
        reader.version(2);
        int count = reader.count("treasury assets");
        List<CoreTreasuryAssetView> assets = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            assets.add(
                    new CoreTreasuryAssetView(
                            reader.text(),
                            reader.longValue(),
                            reader.nonNegativeLong("insurance balance"),
                            reader.nonNegativeLong("insurance deficit"),
                            reader.longValue(),
                            reader.longValue(),
                            reader.longValue(),
                            reader.longValue()));
        }
        reader.requireConsumed();
        return List.copyOf(assets);
    }

    public static byte[] encodeUserState(CoreUserStateView state) {
        Writer writer = new Writer(encodedUserStateLength(state));
        writer.intValue(VERSION);
        writer.intValue(ProductLineWireCode.encode(state.productLine()));
        writer.longValue(state.userId());
        writer.longValue(state.revision());
        writer.intValue(state.positionMode().wireCode());
        writer.intValue(state.balances().size());
        state.balances()
                .forEach(balance -> {
                    writer.text(balance.asset());
                    writer.longValue(balance.availableUnits());
                    writer.longValue(balance.lockedUnits());
                });
        writer.intValue(state.reservations().size());
        state.reservations()
                .forEach(reservation -> {
                    writer.longValue(reservation.orderId());
                    writer.text(reservation.instrumentId());
                    writer.intValue(reservation.kind().wireCode());
                    writer.text(reservation.asset());
                    writer.longValue(reservation.reservedUnits());
                    writer.longValue(reservation.releasedUnits());
                    writer.longValue(reservation.consumedUnits());
                    writer.longValue(reservation.orderQuantitySteps());
                });
        writer.intValue(state.positions().size());
        state.positions()
                .forEach(position -> {
                    writer.text(position.instrumentId());
                    writer.text(position.marginAsset());
                    writer.intValue(position.marginMode().wireCode());
                    writer.intValue(position.positionSide().wireCode());
                    writer.longValue(position.signedQuantitySteps());
                    writer.longValue(position.entryPriceTicks());
                    writer.longValue(position.entryValueTicks());
                    writer.longValue(position.realizedPnlUnits());
                    writer.longValue(position.positionMarginUnits());
                });
        writer.intValue(state.leverages().size());
        state.leverages()
                .forEach(leverage -> {
                    writer.text(leverage.instrumentId());
                    writer.intValue(leverage.marginMode().wireCode());
                    writer.longValue(leverage.leveragePpm());
                });
        return writer.toByteArray();
    }

    private static Writer userStateHeader(
            ProductLine productLine,
            long userId,
            long revision,
            CorePositionMode mode,
            int capacity) {
        return new Writer(capacity)
                .intValue(VERSION)
                .intValue(ProductLineWireCode.encode(productLine))
                .longValue(userId)
                .longValue(revision)
                .intValue(mode.wireCode());
    }

    public static byte[] encodeSingleBalanceUserState(
            ProductLine productLine, long userId, String asset, long available, long locked) {
        return userStateHeader(
                        productLine, userId, 0, CorePositionMode.ONE_WAY, 64 + textLength(asset))
                .intValue(1)
                .text(asset)
                .longValue(available)
                .longValue(locked)
                .intValue(0)
                .intValue(0)
                .intValue(0)
                .toByteArray();
    }

    public static byte[] encodeSingleReservationUserState(
            ProductLine productLine,
            long userId,
            long orderId,
            String instrumentId,
            ReservationKind kind,
            String asset,
            long reserved,
            long released,
            long consumed,
            long orderSteps) {
        return userStateHeader(
                        productLine,
                        userId,
                        0,
                        CorePositionMode.ONE_WAY,
                        96 + textLength(instrumentId) + textLength(asset))
                .intValue(0)
                .intValue(1)
                .longValue(orderId)
                .text(instrumentId)
                .intValue(kind.wireCode())
                .text(asset)
                .longValue(reserved)
                .longValue(released)
                .longValue(consumed)
                .longValue(orderSteps)
                .intValue(0)
                .intValue(0)
                .toByteArray();
    }

    public static byte[] encodeSinglePositionUserState(
            ProductLine productLine,
            long userId,
            String instrumentId,
            String marginAsset,
            CoreMarginMode marginMode,
            CorePositionSide positionSide,
            long signedQuantitySteps,
            long entryPriceTicks,
            long entryValueTicks,
            long realizedPnlUnits,
            long positionMarginUnits) {
        return userStateHeader(
                        productLine,
                        userId,
                        0,
                        CorePositionMode.ONE_WAY,
                        96 + textLength(instrumentId) + textLength(marginAsset))
                .intValue(0)
                .intValue(0)
                .intValue(1)
                .text(instrumentId)
                .text(marginAsset)
                .intValue(marginMode.wireCode())
                .intValue(positionSide.wireCode())
                .longValue(signedQuantitySteps)
                .longValue(entryPriceTicks)
                .longValue(entryValueTicks)
                .longValue(realizedPnlUnits)
                .longValue(positionMarginUnits)
                .intValue(0)
                .toByteArray();
    }

    public static byte[] encodeSingleLeverageUserState(
            ProductLine productLine,
            long userId,
            String instrumentId,
            CoreMarginMode marginMode,
            long leveragePpm) {
        return userStateHeader(
                        productLine,
                        userId,
                        0,
                        CorePositionMode.ONE_WAY,
                        64 + textLength(instrumentId))
                .intValue(0)
                .intValue(0)
                .intValue(0)
                .intValue(1)
                .text(instrumentId)
                .intValue(marginMode.wireCode())
                .longValue(leveragePpm)
                .toByteArray();
    }

    public static byte[] encodeUserMetadataState(
            ProductLine productLine, long userId, long revision, CorePositionMode positionMode) {
        return userStateHeader(productLine, userId, revision, positionMode, 48)
                .intValue(0)
                .intValue(0)
                .intValue(0)
                .intValue(0)
                .toByteArray();
    }

    public static int encodedUserStateLength(CoreUserStateView state) {
        CoreGuards.rejectIf(state == null, "user state is required");
        long length = Integer.BYTES * 4L + Long.BYTES * 2L;
        for (CoreBalanceView balance : state.balances()) {
            length = Math.addExact(length, textLength(balance.asset()) + Long.BYTES * 2L);
        }
        length = Math.addExact(length, Integer.BYTES);
        for (CoreReservationView reservation : state.reservations()) {
            length =
                    Math.addExact(
                            length,
                            Long.BYTES
                                    + textLength(reservation.instrumentId())
                                    + Integer.BYTES
                                    + textLength(reservation.asset())
                                    + Long.BYTES * 4L);
        }
        length = Math.addExact(length, Integer.BYTES);
        for (CorePositionView position : state.positions()) {
            length =
                    Math.addExact(
                            length,
                            textLength(position.instrumentId())
                                    + textLength(position.marginAsset())
                                    + Integer.BYTES * 2L
                                    + Long.BYTES * 5L);
        }
        length = Math.addExact(length, Integer.BYTES);
        for (CoreLeverageView leverage : state.leverages()) {
            length =
                    Math.addExact(
                            length,
                            textLength(leverage.instrumentId()) + Integer.BYTES + Long.BYTES);
        }
        return Math.toIntExact(length);
    }

    public static CoreUserStateView decodeUserState(byte[] encoded) {
        Reader reader = new Reader(encoded);
        reader.version(VERSION);
        ProductLine productLine = ProductLineWireCode.decode(reader.intValue());
        long userId = reader.positiveLong("userId");
        long revision = reader.nonNegativeLong("revision");
        CorePositionMode positionMode = CorePositionMode.fromWireCode(reader.intValue());
        int balanceCount = reader.count("balances");
        List<CoreBalanceView> balances = new ArrayList<>(balanceCount);
        for (int index = 0; index < balanceCount; index++) {
            balances.add(
                    new CoreBalanceView(
                            reader.text(),
                            reader.nonNegativeLong("availableUnits"),
                            reader.nonNegativeLong("lockedUnits")));
        }
        int reservationCount = reader.count("reservations");
        List<CoreReservationView> reservations = new ArrayList<>(reservationCount);
        for (int index = 0; index < reservationCount; index++) {
            reservations.add(
                    new CoreReservationView(
                            reader.positiveLong("orderId"),
                            reader.text(),
                            ReservationKind.fromWireCode(reader.intValue()),
                            reader.text(),
                            reader.positiveLong("reservedUnits"),
                            reader.nonNegativeLong("releasedUnits"),
                            reader.nonNegativeLong("consumedUnits"),
                            reader.positiveLong("orderQuantitySteps")));
        }
        int positionCount = reader.count("positions");
        List<CorePositionView> positions = new ArrayList<>(positionCount);
        for (int index = 0; index < positionCount; index++) {
            String instrumentId = reader.text();
            String marginAsset = reader.text();
            CoreMarginMode marginMode = CoreMarginMode.fromWireCode(reader.intValue());
            CorePositionSide positionSide = CorePositionSide.fromWireCode(reader.intValue());
            positions.add(
                    new CorePositionView(
                            instrumentId,
                            marginAsset,
                            marginMode,
                            positionSide,
                            reader.longValue(),
                            reader.nonNegativeLong("entryPriceTicks"),
                            reader.nonNegativeLong("entryValueTicks"),
                            reader.longValue(),
                            reader.nonNegativeLong("positionMarginUnits")));
        }
        int leverageCount = reader.count("leverages");
        List<CoreLeverageView> leverages = new ArrayList<>(leverageCount);
        for (int index = 0; index < leverageCount; index++) {
            leverages.add(
                    new CoreLeverageView(
                            reader.text(),
                            CoreMarginMode.fromWireCode(reader.intValue()),
                            reader.positiveLong("leveragePpm")));
        }
        reader.requireConsumed();
        return new CoreUserStateView(
                productLine,
                userId,
                revision,
                positionMode,
                balances,
                reservations,
                positions,
                leverages);
    }

    public static byte[] encodeOrderState(CoreOrderStateView state) {
        var output =
                java.nio.ByteBuffer.allocate(encodedOrderStateLength(state))
                        .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        writeOrderState(output, state);
        return output.array();
    }

    public static int encodedOrderStateLength(CoreOrderStateSource state) {
        CoreGuards.rejectIf(state == null, "order state is required");
        long length = Integer.BYTES + Long.BYTES + Integer.BYTES + Long.BYTES;
        length = Math.addExact(length, textLength(state.instrumentId()));
        length = Math.addExact(length, Integer.BYTES + Long.BYTES * 4L);
        length = Math.addExact(length, Byte.BYTES + Integer.BYTES * 4L + Byte.BYTES);
        length = Math.addExact(length, optionalTextLength(state.clientOrderId()));
        length = Math.addExact(length, Long.BYTES * 2L);
        length = Math.addExact(length, Long.BYTES * 8L);
        length = Math.addExact(length, textLength(state.status()) + Long.BYTES);
        return Math.toIntExact(length);
    }

    static void writeOrderState(java.nio.ByteBuffer output, CoreOrderStateSource state) {
        output.putInt(VERSION)
                .putLong(state.orderId())
                .putInt(ProductLineWireCode.encode(state.productLine()))
                .putLong(state.userId());
        putText(output, state.instrumentId(), false);
        output.putInt(state.side().wireCode())
                .putLong(state.priceTicks())
                .putLong(state.quantitySteps())
                .putLong(state.executedQuantitySteps())
                .putLong(state.remainingQuantitySteps())
                .put((byte) (state.reduceOnly() ? 1 : 0))
                .putInt(state.marginMode().wireCode())
                .putInt(state.positionSide().wireCode())
                .putInt(state.orderType().wireCode())
                .putInt(state.timeInForce().wireCode())
                .put((byte) (state.postOnly() ? 1 : 0));
        putText(output, state.clientOrderId(), true);
        output.putLong(state.commandId().getMostSignificantBits())
                .putLong(state.commandId().getLeastSignificantBits())
                .putLong(state.makerFeeRatePpm())
                .putLong(state.takerFeeRatePpm())
                .putLong(state.cumulativeFeeUnits())
                .putLong(state.executedValueHigh())
                .putLong(state.executedValueLow())
                .putLong(state.createdAtEpochMillis())
                .putLong(state.updatedAtEpochMillis())
                .putLong(state.clusterPosition());
        putText(output, state.status(), false);
        output.putLong(state.revision());
    }

    static void putText(java.nio.ByteBuffer output, String value, boolean optional) {
        putText(output, value, optional, MAX_TEXT_BYTES);
    }

    static void putText(java.nio.ByteBuffer output, String value, boolean optional, int maxBytes) {
        if (value == null)
            throw new IllegalArgumentException(
                    optional ? "optional query text is required" : "query text is required");
        // The caller sizes the complete message first. Backfill the byte count while
        // encoding instead of scanning every string a second time for its length.
        int lengthOffset = output.position();
        output.putInt(0);
        writeUtf8Bytes(output, value);
        int length = output.position() - lengthOffset - Integer.BYTES;
        CoreGuards.rejectIf(
                length > maxBytes || !optional && length == 0,
                optional ? "invalid optional query text length" : "invalid query text length");
        output.putInt(lengthOffset, length);
    }

    static void writeUtf8Bytes(java.nio.ByteBuffer output, String value) {
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (current < 0x80) {
                output.put((byte) current);
            } else if (current < 0x800) {
                output.put((byte) (0xc0 | current >>> 6));
                output.put((byte) (0x80 | current & 0x3f));
            } else if (Character.isHighSurrogate(current)
                    && index + 1 < value.length()
                    && Character.isLowSurrogate(value.charAt(index + 1))) {
                int codePoint = Character.toCodePoint(current, value.charAt(++index));
                output.put((byte) (0xf0 | codePoint >>> 18));
                output.put((byte) (0x80 | codePoint >>> 12 & 0x3f));
                output.put((byte) (0x80 | codePoint >>> 6 & 0x3f));
                output.put((byte) (0x80 | codePoint & 0x3f));
            } else if (Character.isSurrogate(current)) {
                output.put((byte) '?');
            } else {
                output.put((byte) (0xe0 | current >>> 12));
                output.put((byte) (0x80 | current >>> 6 & 0x3f));
                output.put((byte) (0x80 | current & 0x3f));
            }
        }
    }

    private static int textLength(String value) {
        CoreGuards.rejectIf(value == null, "query text is required");
        int bytes = utf8Length(value);
        CoreGuards.rejectIf(bytes == 0 || bytes > MAX_TEXT_BYTES, "invalid query text length");
        return Math.addExact(Integer.BYTES, bytes);
    }

    private static int optionalTextLength(String value) {
        CoreGuards.rejectIf(value == null, "optional query text is required");
        int bytes = utf8Length(value);
        CoreGuards.rejectIf(bytes > MAX_TEXT_BYTES, "invalid optional query text length");
        return Math.addExact(Integer.BYTES, bytes);
    }

    public static int utf8Length(String value) {
        int length = 0;
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (current < 0x80) length++;
            else if (current < 0x800) length += 2;
            else if (Character.isHighSurrogate(current)
                    && index + 1 < value.length()
                    && Character.isLowSurrogate(value.charAt(index + 1))) {
                length += 4;
                index++;
            } else if (Character.isSurrogate(current)) length++;
            else length += 3;
        }
        return length;
    }

    private static void writeOrderState(Writer writer, CoreOrderStateView state) {
        writer.intValue(VERSION);
        writer.longValue(state.orderId());
        writer.intValue(ProductLineWireCode.encode(state.productLine()));
        writer.longValue(state.userId());
        writer.text(state.instrumentId());
        writer.intValue(state.side().wireCode());
        writer.longValue(state.priceTicks());
        writer.longValue(state.quantitySteps());
        writer.longValue(state.executedQuantitySteps());
        writer.longValue(state.remainingQuantitySteps());
        writer.byteValue(state.reduceOnly() ? 1 : 0);
        writer.intValue(state.marginMode().wireCode());
        writer.intValue(state.positionSide().wireCode());
        writer.intValue(state.orderType().wireCode());
        writer.intValue(state.timeInForce().wireCode());
        writer.byteValue(state.postOnly() ? 1 : 0);
        writer.optionalText(state.clientOrderId());
        writer.longValue(state.commandId().getMostSignificantBits());
        writer.longValue(state.commandId().getLeastSignificantBits());
        writer.longValue(state.makerFeeRatePpm());
        writer.longValue(state.takerFeeRatePpm());
        writer.longValue(state.cumulativeFeeUnits());
        writer.longValue(state.executedValueHigh());
        writer.longValue(state.executedValueLow());
        writer.longValue(state.createdAtEpochMillis());
        writer.longValue(state.updatedAtEpochMillis());
        writer.longValue(state.clusterPosition());
        writer.text(state.status());
        writer.longValue(state.revision());
    }

    public static CoreOrderStateView decodeOrderState(byte[] encoded) {
        return decodeOrderState(encoded, 0, encoded == null ? 0 : encoded.length);
    }

    static CoreOrderStateView decodeOrderState(byte[] encoded, int offset, int length) {
        Reader reader = new Reader(encoded, offset, length);
        CoreOrderStateView state = readOrderState(reader);
        reader.requireConsumed();
        return state;
    }

    private static CoreOrderStateView readOrderState(Reader reader) {
        reader.version(VERSION);
        long orderId = reader.positiveLong("orderId");
        ProductLine productLine = ProductLineWireCode.decode(reader.intValue());
        long userId = reader.positiveLong("userId");
        String instrumentId = reader.text();
        CoreOrderSide side = CoreOrderSide.fromWireCode(reader.intValue());
        long priceTicks = reader.nonNegativeLong("priceTicks");
        long quantitySteps = reader.positiveLong("quantitySteps");
        long executed = reader.nonNegativeLong("executedQuantitySteps");
        long remaining = reader.nonNegativeLong("remainingQuantitySteps");
        boolean reduceOnly = reader.booleanValue();
        CoreMarginMode marginMode = CoreMarginMode.fromWireCode(reader.intValue());
        CorePositionSide positionSide = CorePositionSide.fromWireCode(reader.intValue());
        CoreOrderType orderType = CoreOrderType.fromWireCode(reader.intValue());
        CoreTimeInForce timeInForce = CoreTimeInForce.fromWireCode(reader.intValue());
        boolean postOnly = reader.booleanValue();
        String clientOrderId = reader.optionalText();
        java.util.UUID commandId = new java.util.UUID(reader.longValue(), reader.longValue());
        long makerFee = reader.longValue();
        long takerFee = reader.longValue();
        long cumulativeFee = reader.longValue();
        long valueHigh = reader.longValue();
        long valueLow = reader.longValue();
        long createdAt = reader.nonNegativeLong("createdAt");
        long updatedAt = reader.nonNegativeLong("updatedAt");
        long clusterPosition = reader.nonNegativeLong("clusterPosition");
        return new CoreOrderStateView(
                orderId,
                productLine,
                userId,
                instrumentId,
                side,
                priceTicks,
                quantitySteps,
                executed,
                remaining,
                reduceOnly,
                marginMode,
                positionSide,
                orderType,
                timeInForce,
                postOnly,
                clientOrderId,
                commandId,
                makerFee,
                takerFee,
                cumulativeFee,
                valueHigh,
                valueLow,
                createdAt,
                updatedAt,
                clusterPosition,
                reader.text(),
                reader.positiveLong("revision"));
    }

    public static byte[] encodeOpenOrdersQuery(CoreOpenOrdersQuery query) {
        Writer writer =
                new Writer(
                        Integer.BYTES * 2 + Long.BYTES + optionalTextLength(query.instrumentId()));
        writer.intValue(1);
        writer.optionalText(query.instrumentId());
        writer.longValue(query.beforeOrderId());
        writer.intValue(query.limit());
        return writer.toByteArray();
    }

    public static CoreOpenOrdersQuery decodeOpenOrdersQuery(byte[] encoded) {
        Reader reader = new Reader(encoded);
        reader.version(1);
        CoreOpenOrdersQuery query =
                new CoreOpenOrdersQuery(
                        reader.optionalText(),
                        reader.nonNegativeLong("beforeOrderId"),
                        reader.intValue());
        reader.requireConsumed();
        return query;
    }

    public static byte[] encodeOpenOrders(CoreOpenOrdersView view) {
        Writer writer = new Writer(encodedOpenOrdersLength(view));
        writer.intValue(1);
        writer.intValue(view.orders().size());
        view.orders().forEach(order -> writeOrderState(writer, order));
        return writer.toByteArray();
    }

    public static int encodedOpenOrdersLength(CoreOpenOrdersView view) {
        CoreGuards.rejectIf(view == null, "open orders view is required");
        long length = Integer.BYTES * 2L;
        for (CoreOrderStateView order : view.orders())
            length = Math.addExact(length, encodedOrderStateLength(order));
        return Math.toIntExact(length);
    }

    public static CoreOpenOrdersView decodeOpenOrders(byte[] encoded) {
        return new CoreOpenOrdersView(
                decodeOpenOrdersList(encoded, 0, encoded == null ? 0 : encoded.length));
    }

    static List<CoreOrderStateView> decodeOpenOrdersList(byte[] encoded, int offset, int length) {
        Reader reader = new Reader(encoded, offset, length);
        reader.version(1);
        int count = reader.count("open orders");
        List<CoreOrderStateView> orders = new ArrayList<>(count);
        for (int index = 0; index < count; index++) orders.add(readOrderState(reader));
        reader.requireConsumed();
        return orders;
    }

    private static void writeBookLevels(Writer w, List<CoreBookLevelView> levels) {
        w.intValue(levels.size());
        for (CoreBookLevelView l : levels) {
            w.text(l.instrumentId())
                    .intValue(l.side().wireCode())
                    .longValue(l.priceTicks())
                    .longValue(l.quantitySteps())
                    .longValue(l.orderCount());
        }
    }

    private static List<CoreBookLevelView> readBookLevels(Reader r) {
        int count = r.count("levels");
        List<CoreBookLevelView> levels = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            levels.add(
                    new CoreBookLevelView(
                            r.text(),
                            CoreOrderSide.fromWireCode(r.intValue()),
                            r.positiveLong("priceTicks"),
                            r.positiveLong("quantitySteps"),
                            r.positiveLong("orderCount")));
        }
        return levels;
    }

    public static byte[] encodeOrderBookView(CoreOrderBookView state) {
        Writer w = new Writer().intValue(VERSION).longValue(state.exportSequence());
        writeBookLevels(w, state.levels());
        return w.toByteArray();
    }

    public static byte[] encodeOrderBookQuery(CoreOrderBookQuery query) {
        return new Writer(Integer.BYTES * 2 + optionalTextLength(query.instrumentId()))
                .intValue(1)
                .optionalText(query.instrumentId())
                .intValue(query.depth())
                .toByteArray();
    }

    public static CoreOrderBookQuery decodeOrderBookQuery(byte[] encoded) {
        Reader r = new Reader(encoded);
        r.version(1);
        CoreOrderBookQuery query = new CoreOrderBookQuery(r.optionalText(), r.intValue());
        r.requireConsumed();
        return query;
    }

    public static byte[] encodeOrderBookBootstrapQuery(CoreOrderBookBootstrapQuery q) {
        return new Writer(
                        Integer.BYTES * 3
                                + optionalTextLength(q.snapshotId())
                                + optionalTextLength(q.symbolCursor()))
                .intValue(1)
                .optionalText(q.snapshotId())
                .optionalText(q.symbolCursor())
                .intValue(q.limit())
                .intValue(q.depth())
                .toByteArray();
    }

    public static CoreOrderBookBootstrapQuery decodeOrderBookBootstrapQuery(byte[] encoded) {
        Reader r = new Reader(encoded);
        r.version(1);
        CoreOrderBookBootstrapQuery q =
                new CoreOrderBookBootstrapQuery(
                        r.optionalText(), r.optionalText(), r.intValue(), r.intValue());
        r.requireConsumed();
        return q;
    }

    public static byte[] encodeOrderBookBootstrapPage(CoreOrderBookBootstrapPage page) {
        Writer w =
                new Writer()
                        .intValue(1)
                        .text(page.snapshotId())
                        .longValue(page.exportSequence())
                        .optionalText(page.nextSymbolCursor())
                        .intValue(page.complete() ? 1 : 0);
        writeBookLevels(w, page.levels());
        return w.toByteArray();
    }

    public static CoreOrderBookBootstrapPage decodeOrderBookBootstrapPage(byte[] encoded) {
        Reader r = new Reader(encoded);
        r.version(1);
        String snapshotId = r.text();
        long exportSequence = r.nonNegativeLong("exportSequence");
        String nextSymbolCursor = r.optionalText();
        int completeCode = r.intValue();
        if (completeCode != 0 && completeCode != 1)
            throw new ProtocolException("invalid order-book bootstrap completion flag");
        List<CoreBookLevelView> levels = readBookLevels(r);
        r.requireConsumed();
        return new CoreOrderBookBootstrapPage(
                snapshotId, exportSequence, nextSymbolCursor, completeCode == 1, levels);
    }

    public static CoreOrderBookView decodeOrderBookView(byte[] encoded) {
        Reader r = new Reader(encoded);
        r.version(VERSION);
        long exportSequence = r.nonNegativeLong("exportSequence");
        List<CoreBookLevelView> levels = readBookLevels(r);
        r.requireConsumed();
        return new CoreOrderBookView(exportSequence, levels);
    }
}
