package com.surprising.aeron.service.account;

/** 可投递到账户线程的任务契约。任务先声明输入就绪，再在账户实际拥有者线程执行。 */
public interface AccountLaneCommand {
    void execute(AccountPartition lane);

    default boolean accountReady() {
        return true;
    }
}
