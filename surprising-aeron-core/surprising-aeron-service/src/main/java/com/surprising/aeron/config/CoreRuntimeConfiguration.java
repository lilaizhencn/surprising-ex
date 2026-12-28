package com.surprising.aeron.config;

import com.surprising.aeron.protocol.CoreGuards;

/** 节点启动时一次绑定的执行配置。恢复沿用本节点配置，账户路由仍由快照决定。 */
public record CoreRuntimeConfiguration(
        int laneCompletionSpins,
        int maxPendingMatching,
        int snapshotTimeoutSeconds,
        int ownerInputBatchSize,
        int ownerCommandWindow,
        int decoderCacheSlots,
        int laneInitialEntities,
        SnapshotLimits snapshot,
        java.util.Set<Long> selfTradeAllowedUsers,
        SelfTradePreventionMode selfTradePreventionMode) {
    /** 自成交防范模式；配置在 {@code selfTradeAllowedUsers} 中的做市白名单用户无条件豁免。 */
    public enum SelfTradePreventionMode {
        OFF,
        CANCEL_RESTING,
        CANCEL_AGGRESSOR,
        CANCEL_BOTH
    }

    public CoreRuntimeConfiguration(
            int laneCompletionSpins,
            int maxPendingMatching,
            int snapshotTimeoutSeconds,
            int ownerInputBatchSize,
            int ownerCommandWindow,
            int decoderCacheSlots,
            int laneInitialEntities,
            SnapshotLimits snapshot,
            java.util.Set<Long> selfTradeAllowedUsers) {
        this(
                laneCompletionSpins,
                maxPendingMatching,
                snapshotTimeoutSeconds,
                ownerInputBatchSize,
                ownerCommandWindow,
                decoderCacheSlots,
                laneInitialEntities,
                snapshot,
                selfTradeAllowedUsers,
                SelfTradePreventionMode.CANCEL_RESTING);
    }

    public CoreRuntimeConfiguration {
        requireRange("lane-completion-spins", laneCompletionSpins, 0, Integer.MAX_VALUE);
        requireRange("max-pending-matching", maxPendingMatching, 1, 1 << 20);
        requireRange("snapshot-timeout-seconds", snapshotTimeoutSeconds, 1, 1800);
        requireRange("owner-input-batch-size", ownerInputBatchSize, 1, 256);
        requireRange("owner-command-window", ownerCommandWindow, 64, 4096);
        if (Integer.bitCount(ownerCommandWindow) != 1)
            throw new IllegalArgumentException(
                    "surprising.aeron.owner-command-window must be a power of two");
        requireRange("decoder-cache-slots", decoderCacheSlots, 1, 1 << 20);
        requireRange("lane-initial-entities", laneInitialEntities, 16, 1 << 20);
        CoreGuards.rejectIf(snapshot == null, "snapshot limits are required");
        selfTradeAllowedUsers =
                selfTradeAllowedUsers == null
                        ? java.util.Set.of()
                        : selfTradeAllowedUsers.stream()
                                .filter(java.util.Objects::nonNull)
                                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        selfTradePreventionMode =
                selfTradePreventionMode == null
                        ? SelfTradePreventionMode.CANCEL_RESTING
                        : selfTradePreventionMode;
    }

    private static void requireRange(String name, int value, int min, int max) {
        if (value < min || value > max)
            throw new IllegalArgumentException(
                    "surprising.aeron." + name + " must be in [" + min + "," + max + "]");
    }

    public static CoreRuntimeConfiguration standalone() {
        return CoreConfigLoader.fromSystemProperties().runtimeConfiguration();
    }

    public CoreRuntimeConfiguration withSelfTradeAllowedUsers(java.util.Set<Long> users) {
        return new CoreRuntimeConfiguration(
                laneCompletionSpins,
                maxPendingMatching,
                snapshotTimeoutSeconds,
                ownerInputBatchSize,
                ownerCommandWindow,
                decoderCacheSlots,
                laneInitialEntities,
                snapshot,
                users,
                selfTradePreventionMode);
    }

    public CoreRuntimeConfiguration withSelfTradePreventionMode(SelfTradePreventionMode mode) {
        return new CoreRuntimeConfiguration(
                laneCompletionSpins,
                maxPendingMatching,
                snapshotTimeoutSeconds,
                ownerInputBatchSize,
                ownerCommandWindow,
                decoderCacheSlots,
                laneInitialEntities,
                snapshot,
                selfTradeAllowedUsers,
                mode);
    }

    /** 部署限制与协议硬上限分离，恢复器和编码器使用本次绑定的值。 */
    public record SnapshotLimits(int maxBytes) {
        public SnapshotLimits {
            requireRange(
                    "snapshot.max-bytes",
                    maxBytes,
                    com.surprising.aeron.service.snapshot.SectionedCoreSnapshotCodec
                            .MIN_MAX_SNAPSHOT_BYTES,
                    com.surprising.aeron.service.snapshot.SectionedCoreSnapshotCodec
                            .HARD_MAX_SNAPSHOT_BYTES);
        }
    }
}
