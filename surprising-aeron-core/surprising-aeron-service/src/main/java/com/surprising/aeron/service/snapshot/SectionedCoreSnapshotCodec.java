package com.surprising.aeron.service.snapshot;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.service.core.TradingCore;
import com.surprising.product.api.ProductLine;
import java.util.List;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.Accessors;
import org.agrona.concurrent.UnsafeBuffer;

/** 分段快照 v30 的公开格式入口：封套、段头及基础数据按小端编码。 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
@Accessors(fluent = true, chain = false)
public final class SectionedCoreSnapshotCodec {
    public static final int MAGIC = 0x5358534E;
    public static final int VERSION = 30;
    public static final int ENVELOPE_LENGTH = 12;
    public static final int SECTION_HEADER_LENGTH = 8;
    public static final int HEADER_LENGTH = 81;
    public static final int SOURCE_SEQUENCE_LENGTH = 20;
    public static final int RESULT_FIXED_LENGTH = 76;
    public static final int FOOTER_LENGTH = Long.BYTES;
    public static final int BASE_SECTION_COUNT = 9;
    public static final int MAX_SECTION_COUNT = BASE_SECTION_COUNT + Long.SIZE;
    public static final int DEFAULT_MAX_SNAPSHOT_BYTES = 1024 * 1024 * 1024;
    public static final int MIN_MAX_SNAPSHOT_BYTES = 64 * 1024 * 1024;
    public static final int HARD_MAX_SNAPSHOT_BYTES = Integer.MAX_VALUE - 8;
    public static final int HARD_MAX_SECTION_BYTES =
            HARD_MAX_SNAPSHOT_BYTES - ENVELOPE_LENGTH - MAX_SECTION_COUNT * SECTION_HEADER_LENGTH;

    public static int sectionCount(int accountLaneCount) {
        CoreGuards.rejectIf(
                accountLaneCount < 1 || accountLaneCount > Long.SIZE,
                "invalid account lane section count");
        return BASE_SECTION_COUNT + accountLaneCount;
    }

    public static TradingCore decode(byte[] snapshot, ProductLine expectedProductLine) {
        return recovery(snapshot).decode(expectedProductLine);
    }

    public static TradingCore decode(
            byte[] snapshot,
            ProductLine expectedProductLine,
            com.surprising.aeron.config.CoreRuntimeConfiguration configuration,
            com.surprising.aeron.config.CoreCapacities deploymentTopology) {
        return recovery(snapshot, configuration.snapshot().maxBytes())
                .decode(expectedProductLine, configuration, deploymentTopology);
    }

    public static TradingCore decodePassive(
            byte[] snapshot,
            ProductLine expectedProductLine,
            com.surprising.aeron.config.CoreRuntimeConfiguration configuration,
            com.surprising.aeron.config.CoreCapacities deploymentTopology) {
        return recovery(snapshot, configuration.snapshot().maxBytes())
                .decodePassive(expectedProductLine, configuration, deploymentTopology);
    }

    public static CoreSnapshotManifest manifest(byte[] snapshot, ProductLine expectedProductLine) {
        return recovery(snapshot).manifest(expectedProductLine);
    }

    private static SectionedCoreSnapshotRecovery recovery(byte[] snapshot) {
        return recovery(
                snapshot,
                com.surprising.aeron.config.CoreRuntimeConfiguration.standalone()
                        .snapshot()
                        .maxBytes());
    }

    private static SectionedCoreSnapshotRecovery recovery(
            byte[] snapshot, int maximumSnapshotBytes) {
        if (snapshot == null) throw new ProtocolException("snapshot is null");
        SectionedCoreSnapshotRecovery recovery =
                new SectionedCoreSnapshotRecovery(maximumSnapshotBytes);
        recovery.accept(new UnsafeBuffer(snapshot), 0, snapshot.length);
        return recovery;
    }

    /** 编码后的有序字节片段与总长度。 */
    public static final class SectionedSnapshot {
        @Getter private final List<byte[]> chunks;
        @Getter private final int length;

        public SectionedSnapshot(List<byte[]> chunks, int length) {
            this.chunks = List.copyOf(chunks);
            this.length = length;
        }

        public byte[] toByteArray() {
            byte[] snapshot = new byte[length];
            int offset = 0;
            for (byte[] chunk : chunks()) {
                System.arraycopy(chunk, 0, snapshot, offset, chunk.length);
                offset += chunk.length;
            }
            return snapshot;
        }
    }
}
