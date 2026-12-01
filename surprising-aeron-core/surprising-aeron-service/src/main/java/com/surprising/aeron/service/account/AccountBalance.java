package com.surprising.aeron.service.account;

import lombok.Getter;
import lombok.experimental.Accessors;
/** 账户分片持有的某用户某资产余额，可原位冻结、释放、消耗或入账。本对象只更新两项金额，不自行组织线程或核对整笔交易的资金守恒。 */
@Accessors(fluent = true, chain = false)
public final class AccountBalance {
    @Getter
    private final long userId;
    @Getter
    private final int assetId;
    @Getter
    private long availableUnits;
    @Getter
    private long lockedUnits;

    public AccountBalance(long userId, int assetId, long availableUnits, long lockedUnits) {
        if (userId <= 0 || assetId < 0 || availableUnits < 0 || lockedUnits < 0) {
            throw new IllegalArgumentException("invalid runtime balance");
        }
        this.userId = userId;
        this.assetId = assetId;
        this.availableUnits = availableUnits;
        this.lockedUnits = lockedUnits;
    }

    public void replace(long nextAvailableUnits, long nextLockedUnits) {
        if (nextAvailableUnits < 0 || nextLockedUnits < 0) throw new IllegalArgumentException("invalid runtime balance");
        availableUnits = nextAvailableUnits;
        lockedUnits = nextLockedUnits;
    }

    public void reserve(long units) {
        if (units <= 0 || availableUnits < units) throw new IllegalArgumentException("insufficient runtime balance");
        long nextLockedUnits = Math.addExact(lockedUnits, units);
        long nextAvailableUnits = availableUnits - units;
        availableUnits = nextAvailableUnits;
        lockedUnits = nextLockedUnits;
    }

    public void release(long units) {
        if (units < 0 || lockedUnits < units) throw new IllegalArgumentException("invalid runtime release");
        long nextAvailableUnits = Math.addExact(availableUnits, units);
        long nextLockedUnits = lockedUnits - units;
        lockedUnits = nextLockedUnits;
        availableUnits = nextAvailableUnits;
    }

    public void credit(long units) {
        if (units < 0) throw new IllegalArgumentException("invalid runtime credit");
        availableUnits = Math.addExact(availableUnits, units);
    }
}
