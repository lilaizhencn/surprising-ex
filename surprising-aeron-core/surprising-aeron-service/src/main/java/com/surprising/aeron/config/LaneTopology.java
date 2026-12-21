package com.surprising.aeron.config;

import com.surprising.aeron.protocol.CoreGuards;

/** 每条产品线固定一个撮合引擎和一个账户分区，只允许配置窗口和队列容量。 */
public record LaneTopology(
        int matcherWindowSize, int matchingCompletionCapacity, int accountLaneQueueCapacity) {
    public static final int DEFAULT_MATCHER_WINDOW_SIZE = 4_096;
    public static final int DEFAULT_QUEUE_CAPACITY = 4_096;

    public LaneTopology {
        requirePowerOfTwo(matcherWindowSize, 1, 1 << 20, "matcherWindowSize");
        requirePowerOfTwo(matchingCompletionCapacity, 1, 1 << 20, "matchingCompletionCapacity");
        requirePowerOfTwo(accountLaneQueueCapacity, 1, 1 << 20, "accountLaneQueueCapacity");
    }

    public int matchingEngineCount() {
        return 1;
    }

    public int accountLaneCount() {
        return 1;
    }

    public int matcherShardId(int stableSymbolId) {
        CoreGuards.rejectIf(stableSymbolId <= 0, "stableSymbolId must be positive");
        return 0;
    }

    public int accountLaneId(long userId) {
        CoreGuards.rejectIf(userId <= 0, "userId must be positive");
        return 0;
    }

    public long accountLaneMask(long userId) {
        return 1L << accountLaneId(userId);
    }

    private static void requirePowerOfTwo(int value, int minimum, int maximum, String name) {
        if (value < minimum || value > maximum || (value & (value - 1)) != 0)
            throw new IllegalArgumentException(
                    name + " must be a power of two in [" + minimum + ',' + maximum + ']');
    }
}
