package com.surprising.aeron.support.concurrent;

import lombok.Getter;
import lombok.experimental.Accessors;
/** Matcher 专用工作线程，在线程本身保存负责的订单簿分片编号。 */
public final class MatcherThread extends Thread {
    @Accessors(fluent = true, chain = false)
    @Getter
    private final int shardId;

    public MatcherThread(Runnable target, String name, int shardId) {
        super(null, target, name, 0);
        this.shardId = shardId;
        setDaemon(true);
    }
}
