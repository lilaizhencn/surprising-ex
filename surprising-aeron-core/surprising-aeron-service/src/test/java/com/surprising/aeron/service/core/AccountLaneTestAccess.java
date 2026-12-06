package com.surprising.aeron.service.core;

public final class AccountLaneTestAccess {
    private AccountLaneTestAccess() {}

    public static long handoffEpoch(AccountBook accountBook) {
        return 0L;
    }

    public static void ownerAccess(AccountBook accountBook, boolean access) {}
}
