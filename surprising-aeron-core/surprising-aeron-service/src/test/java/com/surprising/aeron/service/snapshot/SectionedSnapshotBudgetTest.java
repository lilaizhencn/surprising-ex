package com.surprising.aeron.service.snapshot;

import static org.assertj.core.api.Assertions.*;

import com.surprising.aeron.service.core.TradingCore;
import com.surprising.product.api.ProductLine;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class SectionedSnapshotBudgetTest {
    /** 使用真实冻结状态和 Matcher 模块，验证剩余预算在嵌套编码前拒绝。 */
    @Test
    void writerPassesRemainingBudgetToMatcherBeforeEncoding() throws Exception {
        try (var core = new TradingCore(ProductLine.SPOT)) {
            core.activate();
            var state = core.tradingState();
            var fees = core.feePolicies();
            var transfers = core.pendingTransfers();
            long hash =
                    TradingCore.canonicalBusinessStateHash(
                            state.businessStateHash(), fees, transfers);
            var matcher =
                    core.snapshots
                            .captureMatcherSnapshot(19, 0, hash, state, List.of())
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
            var changedFees =
                    java.util.Map.of(
                            1L,
                            new com.surprising.aeron.model.CoreStateModels.CoreFeePolicyState(
                                    1, 1, 7, "", 0, 1, 0, true, 1, 0));
            assertThatThrownBy(() ->
                            SectionedCoreSnapshotWriter.capture(
                                    core,
                                    matcher,
                                    19,
                                    0,
                                    0,
                                    0,
                                    state,
                                    changedFees,
                                    transfers,
                                    hash))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("snapshot rolling hash differs from immutable state audit");
            var image =
                    SectionedCoreSnapshotWriter.capture(
                            core, matcher, 19, 0, 0, 0, state, fees, transfers, hash);
            byte[] encoded =
                    SectionedCoreSnapshotWriter.encode(
                                    image, core.configuration().snapshot().maxBytes())
                            .toByteArray();
            assertThat(
                            SectionedCoreSnapshotWriter.encode(
                                            image, core.configuration().snapshot().maxBytes())
                                    .toByteArray())
                    .containsExactly(encoded);
            ByteBuffer buffer = ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN);
            int sectionCount = buffer.getInt(8);
            int prefixBytes = 0;
            buffer.position(SectionedCoreSnapshotCodec.ENVELOPE_LENGTH);
            for (int section = 0; section < 3; section++) {
                buffer.getInt();
                int length = buffer.getInt();
                prefixBytes += length;
                buffer.position(buffer.position() + length);
            }
            int budget =
                    SectionedCoreSnapshotCodec.ENVELOPE_LENGTH
                            + sectionCount * SectionedCoreSnapshotCodec.SECTION_HEADER_LENGTH
                            + SectionedCoreSnapshotCodec.FOOTER_LENGTH
                            + prefixBytes
                            + 64;
            assertThatThrownBy(() -> SectionedCoreSnapshotWriter.encode(image, budget))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("matcher snapshot exceeds maximum size");
        }
    }
}
