package com.surprising.aeron.protocol.export;

import static org.assertj.core.api.Assertions.assertThat;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.export.CoreExportModels.*;
import com.surprising.product.api.ProductLine;
import java.util.*;
import org.junit.jupiter.api.Test;

class CoreProjectionBatchCodecTest {
    @Test
    void roundTripsCompactBinaryProjectionBatch() {
        UUID cmdId = UUID.randomUUID();
        byte[] tradePayload = new byte[25];
        Arrays.fill(tradePayload, (byte) 7);
        var frame =
                new RealtimeFrame(
                        ProductLine.LINEAR_PERPETUAL,
                        RealtimeFrame.Kind.TRADE,
                        42L,
                        101L,
                        1,
                        1700000000000L,
                        0L,
                        "604",
                        "trade-1",
                        tradePayload);
        var cmdResult =
                new CommittedCommandResult(
                        ProductLine.LINEAR_PERPETUAL,
                        42L,
                        cmdId,
                        CoreMessageType.PLACE_ORDER,
                        "cid-1",
                        "604",
                        ResponseStatus.APPLIED,
                        CoreResultCode.NONE,
                        1L,
                        999L,
                        1700000000000L,
                        List.of());
        var fee =
                new CoreTradeFeeObservation(
                        777L, 42L, "604", "USDT", 1250L, 999L, 1700000000000L);
        var flow =
                new CommittedBalanceFlow(
                        ProductLine.LINEAR_PERPETUAL,
                        42L,
                        cmdId,
                        "USDT",
                        "-1000",
                        "99000",
                        999L,
                        1700000000000L,
                        null);

        var event =
                new CoreProjectionBatchEvent(
                        ProductLine.LINEAR_PERPETUAL,
                        101L,
                        999L,
                        1700000000000L,
                        List.of(frame),
                        List.of(cmdResult),
                        List.of(),
                        List.of(flow),
                        List.of(),
                        List.of(fee),
                        List.of(),
                        List.of(),
                        List.of(),
                        null);

        var scratch = new CoreProjectionBatchCodec.ScratchBuffer(1024);
        byte[] encoded = CoreProjectionBatchCodec.encode(event, scratch, null);
        assertThat(CoreProjectionBatchCodec.isBinary(encoded)).isTrue();

        CoreProjectionBatchEvent decoded = CoreProjectionBatchCodec.decode(encoded, null);
        assertThat(decoded.product()).isEqualTo(ProductLine.LINEAR_PERPETUAL);
        assertThat(decoded.exportSequence()).isEqualTo(101L);
        assertThat(decoded.clusterPosition()).isEqualTo(999L);
        assertThat(decoded.orderChanges()).hasSize(1);
        assertThat(decoded.orderChanges().getFirst().userId()).isEqualTo(42L);
        assertThat(decoded.orderChanges().getFirst().snapshotId()).isEqualTo(0L);
        assertThat(decoded.orderChanges().getFirst().payload()).isEqualTo(tradePayload);
        assertThat(decoded.commandResults()).containsExactly(cmdResult);
        assertThat(decoded.feeObservations()).containsExactly(fee);
        assertThat(decoded.balanceFlows()).containsExactly(flow);
    }
}
