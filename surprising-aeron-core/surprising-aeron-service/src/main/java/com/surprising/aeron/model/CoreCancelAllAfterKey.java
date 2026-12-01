package com.surprising.aeron.model;

/** 断线保护或倒计时撤单的查找键，用用户编号和币对范围定位一份定时撤单状态。 */
public record CoreCancelAllAfterKey(long userId, String symbolScope) implements Comparable<CoreCancelAllAfterKey> {
    public CoreCancelAllAfterKey {
        if (userId <= 0 || symbolScope == null || symbolScope.isBlank()) {
            throw new IllegalArgumentException("invalid cancel-all-after key");
        }
    }

    @Override
    public int compareTo(CoreCancelAllAfterKey other) {
        int userOrder = Long.compare(userId, other.userId);
        return userOrder != 0 ? userOrder : symbolScope.compareTo(other.symbolScope);
    }
}
