package com.surprising.aeron.protocol;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.WireCodec.*;
import java.util.ArrayList;
import java.util.List;

public final class CoreRiskQueryCodec {
    private CoreRiskQueryCodec() {}

    public static byte[] encode(List<CoreRiskSnapshotView> values) {
        Writer w = new Writer(4 + values.size() * 140).intValue(values.size());
        for (var v : values) {
            w.longValue(v.userId())
                    .text(v.instrumentId())
                    .intValue(v.marginMode().wireCode())
                    .intValue(v.positionSide().wireCode())
                    .text(v.settleAsset())
                    .longValue(v.signedQuantitySteps())
                    .longValue(v.entryPriceTicks())
                    .longValue(v.markPriceTicks())
                    .longValue(v.notionalUnits())
                    .longValue(v.positionMarginUnits())
                    .longValue(v.priceSequence())
                    .longValue(v.walletBalanceUnits())
                    .longValue(v.equityUnits())
                    .longValue(v.unrealizedPnlUnits())
                    .longValue(v.maintenanceMarginUnits())
                    .longValue(v.marginRatioPpm())
                    .text(v.status());
        }
        return w.toByteArray();
    }

    public static List<CoreRiskSnapshotView> decode(byte[] payload) {
        Reader r = new Reader(payload);
        int count = r.count("risk state", 10000);
        List<CoreRiskSnapshotView> values = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            values.add(
                    new CoreRiskSnapshotView(
                            r.longValue(),
                            r.text(),
                            CoreMarginMode.fromWireCode(r.intValue()),
                            CorePositionSide.fromWireCode(r.intValue()),
                            r.text(),
                            r.longValue(),
                            r.longValue(),
                            r.longValue(),
                            r.longValue(),
                            r.longValue(),
                            r.longValue(),
                            r.longValue(),
                            r.longValue(),
                            r.longValue(),
                            r.longValue(),
                            r.longValue(),
                            r.text()));
        }
        r.requireConsumed();
        return List.copyOf(values);
    }
}
