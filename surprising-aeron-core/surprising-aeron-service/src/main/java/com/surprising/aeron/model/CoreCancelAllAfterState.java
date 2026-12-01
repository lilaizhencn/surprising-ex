package com.surprising.aeron.model;

import com.surprising.aeron.protocol.CoreCancelAllAfterStatus;
import com.surprising.aeron.protocol.CoreCancelAllAfterView;

/** 一份倒计时撤单状态，保存适用范围、触发时刻和修订号。实际撤单由业务流程执行，这份记录用来恢复和展示进度。 */
public record CoreCancelAllAfterState(long userId, String symbolScope, CoreCancelAllAfterStatus status,
        long triggerAtEpochMillis,
        long updatedAtEpochMillis,
        long revision) {
    private static final long CLAIM_LEASE_MILLIS = 30_000L;

    public CoreCancelAllAfterState {
        if (userId <= 0 || symbolScope == null || symbolScope.isBlank() || status == null
                || triggerAtEpochMillis < 0 || updatedAtEpochMillis <= 0 || revision <= 0) {
            throw new IllegalArgumentException("invalid cancel-all-after view");
        }
        if (status == CoreCancelAllAfterStatus.ACTIVE && triggerAtEpochMillis == 0) {
            throw new IllegalArgumentException("active cancel-all-after timer requires trigger time");
        }
    }

    public CoreCancelAllAfterKey key() { return new CoreCancelAllAfterKey(userId, symbolScope); }

    public boolean claimableAt(long nowEpochMillis) {
        return (status == CoreCancelAllAfterStatus.ACTIVE && triggerAtEpochMillis <= nowEpochMillis)
                || (status == CoreCancelAllAfterStatus.TRIGGERING
                && nowEpochMillis - updatedAtEpochMillis >= CLAIM_LEASE_MILLIS);
    }

    public CoreCancelAllAfterView view() {
        return new CoreCancelAllAfterView(userId, symbolScope, status, triggerAtEpochMillis,
                updatedAtEpochMillis, revision);
    }
}
