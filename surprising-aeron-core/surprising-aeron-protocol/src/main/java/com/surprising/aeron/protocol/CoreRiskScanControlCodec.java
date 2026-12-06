package com.surprising.aeron.protocol;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.WireCodec.*;

public final class CoreRiskScanControlCodec {
    private static final int VERSION = 1;

    private CoreRiskScanControlCodec() {}

    public static byte[] encodeCommand(UpdateRiskScanControlCommand c) {
        return new Writer(128)
                .intValue(VERSION)
                .longValue(c.expectedVersion())
                .bool(c.enabled())
                .longValue(c.scanDelayMs())
                .intValue(c.scanBatchSize())
                .shortText(c.ruleName())
                .shortText(c.adminUserId())
                .shortText(c.reason())
                .toByteArray();
    }

    public static UpdateRiskScanControlCommand decodeCommand(byte[] payload) {
        Reader r = new Reader(payload);
        r.version(VERSION);
        long v = r.longValue();
        boolean enabled = r.booleanValue();
        long delay = r.longValue();
        int batch = r.intValue();
        String rule = r.shortText(), admin = r.shortText(), reason = r.shortText();
        r.requireConsumed();
        return new UpdateRiskScanControlCommand(v, rule, enabled, delay, batch, admin, reason);
    }

    public static byte[] encodeView(CoreRiskScanControlView v) {
        return new Writer(128)
                .intValue(VERSION)
                .longValue(v.version())
                .bool(v.enabled())
                .longValue(v.scanDelayMs())
                .intValue(v.scanBatchSize())
                .shortText(v.ruleName())
                .shortText(v.updatedBy())
                .shortText(v.reason())
                .longValue(v.updatedAtEpochMillis())
                .toByteArray();
    }

    public static CoreRiskScanControlView decodeView(byte[] payload) {
        Reader r = new Reader(payload);
        r.version(VERSION);
        long v = r.longValue();
        boolean enabled = r.booleanValue();
        long delay = r.longValue();
        int batch = r.intValue();
        String rule = r.shortText(), by = r.shortText(), reason = r.shortText();
        long updatedAt = r.longValue();
        r.requireConsumed();
        return new CoreRiskScanControlView(v, rule, enabled, delay, batch, by, reason, updatedAt);
    }
}
