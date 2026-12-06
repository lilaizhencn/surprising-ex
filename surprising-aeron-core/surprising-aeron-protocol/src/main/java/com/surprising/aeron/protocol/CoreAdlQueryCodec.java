package com.surprising.aeron.protocol;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.WireCodec.*;
import java.util.ArrayList;
import java.util.List;

public final class CoreAdlQueryCodec {
    private CoreAdlQueryCodec() {}

    public static byte[] encodeQuery(String asset, int limit) {
        String normalized = asset.trim().toUpperCase();
        int byteLength = CoreStateQueryCodec.utf8Length(normalized);
        CoreGuards.rejectIf(
                byteLength < 2 || byteLength > 20 || limit < 1 || limit > 1000,
                "invalid ADL candidate query");
        return new Writer(32).text(normalized, 20, false).intValue(limit).toByteArray();
    }

    public static Query decodeQuery(byte[] payload) {
        Reader r = new Reader(payload);
        String asset = r.text();
        int limit = r.intValue();
        r.requireConsumed();
        if (limit < 1 || limit > 1000) throw new ProtocolException("invalid ADL query limit");
        return new Query(asset, limit);
    }

    public static byte[] encodeCandidates(List<CoreAdlCandidateView> candidates) {
        Writer w = new Writer(4 + candidates.size() * 128).intValue(candidates.size());
        for (var v : candidates) {
            w.longValue(v.userId())
                    .text(v.instrumentId())
                    .text(v.asset())
                    .intValue(v.marginMode().wireCode())
                    .intValue(v.positionSide().wireCode())
                    .longValue(v.signedQuantitySteps())
                    .longValue(v.entryPriceTicks())
                    .longValue(v.markPriceTicks())
                    .longValue(v.markPriceSequence())
                    .longValue(v.notionalUnits())
                    .longValue(v.unrealizedProfitUnits())
                    .longValue(v.marginUnits())
                    .longValue(v.profitRatePpm())
                    .longValue(v.effectiveLeveragePpm())
                    .longValue(v.priorityScorePpm());
        }
        return w.toByteArray();
    }

    public static List<CoreAdlCandidateView> decodeCandidates(byte[] payload) {
        Reader r = new Reader(payload);
        int count = r.count("ADL candidate", 1000);
        List<CoreAdlCandidateView> result = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            result.add(
                    new CoreAdlCandidateView(
                            r.longValue(),
                            r.text(),
                            r.text(),
                            CoreMarginMode.fromWireCode(r.intValue()),
                            CorePositionSide.fromWireCode(r.intValue()),
                            r.longValue(),
                            r.longValue(),
                            r.longValue(),
                            r.longValue(),
                            r.longValue(),
                            r.longValue(),
                            r.longValue(),
                            r.longValue(),
                            r.longValue(),
                            r.longValue()));
        }
        r.requireConsumed();
        return List.copyOf(result);
    }

    public record Query(String asset, int limit) {}
}
