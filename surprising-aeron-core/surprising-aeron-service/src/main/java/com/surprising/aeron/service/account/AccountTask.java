package com.surprising.aeron.service.account;

/** Owner 内联执行的账户操作。 */
@FunctionalInterface
public interface AccountTask {
    void execute(AccountState lane);
}
