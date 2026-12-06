package com.surprising.aeron.protocol;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.WireCodec.*;
import com.surprising.product.api.ProductLine;
import java.util.ArrayList;
import java.util.List;

public final class CoreLiquidationWorkCodec {
    private static final int VERSION = 4;
    private static final int MAX_ACTIONS = 1_000;
    private static final int MAX_TEXT_BYTES = 64;
    private static final CoreLiquidationWorkView.Purpose[] PURPOSES =
            CoreLiquidationWorkView.Purpose.values();

    private CoreLiquidationWorkCodec() {}

    public static byte[] encodeQuery(
            ProductLine productLine,
            CoreLiquidationWorkView.Purpose purpose,
            long afterLiquidationId,
            int maxItems,
            int maxBytes) {
        return encodeQuery(
                new CoreLiquidationWorkView.Query(
                        productLine, purpose, afterLiquidationId, maxItems, maxBytes));
    }

    public static byte[] encodeQuery(CoreLiquidationWorkView.Query query) {
        return new Writer(22)
                .intValue(VERSION)
                .byteValue(ProductLineWireCode.encode(query.productLine()))
                .byteValue(query.purpose().ordinal())
                .longValue(query.afterLiquidationId())
                .intValue(query.maxItems())
                .intValue(query.maxBytes())
                .toByteArray();
    }

    public static CoreLiquidationWorkView.Query decodeQuery(byte[] encoded) {
        Reader reader = new Reader(encoded);
        reader.version(VERSION);
        ProductLine productLine = ProductLineWireCode.decode(reader.byteValue());
        int purposeCode = reader.byteValue();
        if (purposeCode >= PURPOSES.length)
            throw new ProtocolException("invalid liquidation work purpose");
        long cursor = reader.nonNegativeLong("afterLiquidationId");
        int maxItems = reader.intValue(), maxBytes = reader.intValue();
        reader.requireConsumed();
        try {
            return new CoreLiquidationWorkView.Query(
                    productLine, PURPOSES[purposeCode], cursor, maxItems, maxBytes);
        } catch (IllegalArgumentException e) {
            throw new ProtocolException(e.getMessage());
        }
    }

    public static byte[] encodeWork(CoreLiquidationWorkView work) {
        CoreGuards.rejectIf(
                work.actions().size() + work.resolutions().size() > MAX_ACTIONS,
                "too many liquidation work items");
        Writer w =
                new Writer(
                        emptyWorkLength(work.riskScanContinuation())
                                + work.actions().size() * 96
                                + work.resolutions().size() * 96);
        w.intValue(VERSION)
                .byteValue(ProductLineWireCode.encode(work.productLine()))
                .longValue(work.nextCursorLiquidationId())
                .bool(work.complete())
                .bool(work.riskScanPending());
        if (work.riskScanPending()) {
            CoreRiskScanContinuation c = work.riskScanContinuation();
            w.text(c.instrumentId(), MAX_TEXT_BYTES, false)
                    .longValue(c.priceSequence())
                    .longValue(c.lastUserId());
        }
        w.intValue(work.actions().size());
        for (CoreLiquidationActionView a : work.actions()) {
            w.longValue(a.liquidationId())
                    .longValue(a.userId())
                    .text(a.instrumentId(), MAX_TEXT_BYTES, false)
                    .intValue(a.marginMode().wireCode())
                    .intValue(a.positionSide().wireCode())
                    .longValue(a.triggerPriceSequence())
                    .longValue(a.signedQuantitySteps())
                    .longValue(a.closeQuantitySteps())
                    .longValue(a.markPriceTicks())
                    .text(a.status(), MAX_TEXT_BYTES, false)
                    .longValue(a.cursorOrderId());
        }
        w.intValue(work.resolutions().size());
        for (CoreLiquidationWorkView.Resolution r : work.resolutions()) {
            w.longValue(r.liquidationId())
                    .longValue(r.userId())
                    .text(r.instrumentId(), MAX_TEXT_BYTES, false)
                    .text(r.asset(), MAX_TEXT_BYTES, false)
                    .intValue(r.marginMode().wireCode())
                    .intValue(r.positionSide().wireCode())
                    .longValue(r.triggerPriceSequence())
                    .longValue(r.signedQuantitySteps())
                    .longValue(r.deficitUnits())
                    .longValue(r.recommendedCoveredUnits())
                    .byteValue(r.purpose().ordinal());
        }
        return w.toByteArray();
    }

    public static int emptyWorkLength(CoreRiskScanContinuation continuation) {
        int length = Integer.BYTES * 3 + Byte.BYTES * 3 + Long.BYTES;
        return continuation == null
                ? length
                : Math.addExact(length, textLength(continuation.instrumentId()) + Long.BYTES * 2);
    }

    public static int actionLength(CoreLiquidationActionView action) {
        return Math.addExact(
                Long.BYTES * 7 + Integer.BYTES * 2,
                Math.addExact(textLength(action.instrumentId()), textLength(action.status())));
    }

    public static int resolutionLength(CoreLiquidationWorkView.Resolution resolution) {
        return Math.addExact(
                Long.BYTES * 6 + Integer.BYTES * 2 + Byte.BYTES,
                Math.addExact(
                        textLength(resolution.instrumentId()), textLength(resolution.asset())));
    }

    private static int textLength(String value) {
        CoreGuards.rejectIf(value == null, "invalid text");
        int bytes = CoreStateQueryCodec.utf8Length(value);
        CoreGuards.rejectIf(bytes < 1 || bytes > MAX_TEXT_BYTES, "invalid text");
        return Integer.BYTES + bytes;
    }

    public static CoreLiquidationWorkView decodeWork(byte[] encoded) {
        Reader reader = new Reader(encoded);
        reader.version(VERSION);
        ProductLine productLine = ProductLineWireCode.decode(reader.byteValue());
        long nextCursor = reader.nonNegativeLong("nextCursorLiquidationId");
        boolean complete = reader.booleanValue(), pending = reader.booleanValue();
        CoreRiskScanContinuation continuation = null;
        if (pending) {
            try {
                continuation =
                        new CoreRiskScanContinuation(
                                reader.text(),
                                reader.nonNegativeLong("priceSequence"),
                                reader.nonNegativeLong("lastUserId"));
            } catch (IllegalArgumentException e) {
                throw new ProtocolException(e.getMessage());
            }
        }
        int count = reader.count("liquidation action", MAX_ACTIONS);
        List<CoreLiquidationActionView> actions = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            actions.add(
                    new CoreLiquidationActionView(
                            reader.positiveLong("liquidationId"),
                            reader.positiveLong("userId"),
                            reader.text(),
                            CoreMarginMode.fromWireCode(reader.intValue()),
                            CorePositionSide.fromWireCode(reader.intValue()),
                            reader.positiveLong("triggerPriceSequence"),
                            reader.nonZeroLong("signedQuantitySteps"),
                            reader.positiveLong("closeQuantitySteps"),
                            reader.positiveLong("markPriceTicks"),
                            reader.text(),
                            reader.nonNegativeLong("cursorOrderId")));
        }
        int resolutionCount = reader.count("liquidation resolution", MAX_ACTIONS - count);
        List<CoreLiquidationWorkView.Resolution> resolutions = new ArrayList<>(resolutionCount);
        for (int i = 0; i < resolutionCount; i++) {
            long id = reader.positiveLong("liquidationId"), uid = reader.positiveLong("userId");
            String inst = reader.text(), asset = reader.text();
            CoreMarginMode mm = CoreMarginMode.fromWireCode(reader.intValue());
            CorePositionSide ps = CorePositionSide.fromWireCode(reader.intValue());
            long seq = reader.positiveLong("triggerPriceSequence"),
                    qty = reader.nonZeroLong("signedQuantitySteps");
            long deficit = reader.positiveLong("deficitUnits"),
                    covered = reader.nonNegativeLong("recommendedCoveredUnits");
            int purposeCode = reader.byteValue();
            if (purposeCode <= CoreLiquidationWorkView.Purpose.EXECUTION.ordinal()
                    || purposeCode >= PURPOSES.length) {
                throw new ProtocolException("invalid liquidation resolution purpose");
            }
            resolutions.add(
                    new CoreLiquidationWorkView.Resolution(
                            id,
                            uid,
                            inst,
                            asset,
                            mm,
                            ps,
                            seq,
                            qty,
                            deficit,
                            covered,
                            PURPOSES[purposeCode]));
        }
        reader.requireConsumed();
        try {
            return new CoreLiquidationWorkView(
                    productLine, nextCursor, complete, continuation, actions, resolutions);
        } catch (IllegalArgumentException e) {
            throw new ProtocolException(e.getMessage());
        }
    }
}
