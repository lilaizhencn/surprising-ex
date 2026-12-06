package com.surprising.aeron.service.core;

/** 单线程核心模式下 Owner 即唯一执行线程，此哨兵保持空实现以兼容现有业务测试。 */
public final class OwnerAccountReadGuard implements AutoCloseable {
    public OwnerAccountReadGuard(AccountBook accountBook) {}

    @Override
    public void close() {}
}
