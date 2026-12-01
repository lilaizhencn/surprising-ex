package com.surprising.aeron.bootstrap.account;

import com.surprising.aeron.service.account.AccountPartition;
import java.util.Objects;
import lombok.Getter;
import lombok.experimental.Accessors;

/** 账户 Lane 专用的线程，在线程对象里直接记住它负责的账户分区。业务代码检查当前线程就能找到所属 Lane，不需要逐个扫描其他工作线程。 */
public final class LaneThread extends Thread {
    @Accessors(fluent = true, chain = false)
    @Getter
    private final AccountPartition lane;

    public LaneThread(String name, Runnable target, AccountPartition lane) {
        super(null, target, Objects.requireNonNull(name, "name"), 0, false);
        this.lane = Objects.requireNonNull(lane, "lane");
        setDaemon(true);
    }
}
