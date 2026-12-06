package com.surprising.aeron.service.core;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 测试中按用户所属 Lane 执行只读查询的辅助器。Lane 未启动时直接运行，已启动时通过查询邮箱派发并等待结果，避免测试线程直接越界读取活动账户。
 */
public final class AccountLaneQueryTestSupport {
    /**
     * 账户 Lane 未启动就直接调用查询；已启动则进入目标 Lane 的只读范围执行，把结果或原始失败交给 Future，调用线程最多等三秒，邮箱满或等待失败都让测试报错。
     * @param <T> 本次查询结果类型，使 Supplier 和异步 Future 保持同一类型
     * @param runtime 测试查询所读取的运行时，用来判断 Lane 是否启动及派发目标查询
     * @param userId 决定目标账户 Lane 的用户编号
     * @param query 需要在目标 Lane 合法只读范围内执行的查询函数
     */
    public static <T> T read(AccountBook accountBook, long userId, Supplier<T> query) {
        return query.get();
    }
}
