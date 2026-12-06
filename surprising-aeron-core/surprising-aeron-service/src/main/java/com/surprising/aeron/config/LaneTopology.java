package com.surprising.aeron.config;

import com.surprising.aeron.protocol.CoreGuards;

/**
 * 产品 Core 内的执行路由。同一产品账户的全部资产、全仓/逐仓持仓、冻结及风险状态必须留在同一 Lane。matcher
 * 数量和币对路由不得改变保证金共享范围。路由和种子随快照保存，恢复时不能重新按当前配置分配已有账户。
 */
public record LaneTopology(
        int matchingEngineCount,
        int accountLaneCount,
        long accountLaneSeed,
        int matcherWindowSize,
        int matchingCompletionCapacity,
        int accountLaneQueueCapacity) {
    public static final int DEFAULT_MATCHING_ENGINE_COUNT = 1;
    public static final int DEFAULT_ACCOUNT_LANE_COUNT = 1;
    public static final long DEFAULT_ACCOUNT_LANE_SEED = 0x6a09e667f3bcc909L;
    public static final int DEFAULT_MATCHER_WINDOW_SIZE = 4_096;
    public static final int DEFAULT_QUEUE_CAPACITY = 4_096;

    public LaneTopology {
        requirePowerOfTwo(matchingEngineCount, 1, 64, "matchingEngineCount");
        requirePowerOfTwo(accountLaneCount, 1, Long.SIZE, "accountLaneCount");
        requirePowerOfTwo(matcherWindowSize, 1, 1 << 20, "matcherWindowSize");
        requirePowerOfTwo(matchingCompletionCapacity, 1, 1 << 20, "matchingCompletionCapacity");
        requirePowerOfTwo(accountLaneQueueCapacity, 1, 1 << 20, "accountLaneQueueCapacity");
    }

    public int matcherShardMask() {
        return matchingEngineCount - 1;
    }

    public int matcherShardId(int stableSymbolId) {
        CoreGuards.rejectIf(stableSymbolId <= 0, "stableSymbolId must be positive");
        return stableSymbolId & matcherShardMask();
    }

    public int accountLaneId(long userId) {
        CoreGuards.rejectIf(userId <= 0, "userId must be positive");
        return (int) (mix64(userId ^ accountLaneSeed) & (accountLaneCount - 1L));
    }

    public long accountLaneMask(long userId) {
        return 1L << accountLaneId(userId);
    }

    private static void requirePowerOfTwo(int value, int minimum, int maximum, String name) {
        if (value < minimum || value > maximum || (value & (value - 1)) != 0)
            throw new IllegalArgumentException(
                    name + " must be a power of two in [" + minimum + ',' + maximum + ']');
    }

    private static long mix64(long value) {
        long mixed = value;
        mixed = (mixed ^ (mixed >>> 30)) * 0xbf58476d1ce4e5b9L;
        mixed = (mixed ^ (mixed >>> 27)) * 0x94d049bb133111ebL;
        return mixed ^ (mixed >>> 31);
    }
}
