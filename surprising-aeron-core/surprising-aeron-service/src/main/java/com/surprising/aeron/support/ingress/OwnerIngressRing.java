package com.surprising.aeron.support.ingress;

import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.protocol.CommandFingerprint;
import com.surprising.aeron.protocol.CoreMessage;
import lombok.Getter;
import lombok.Setter;
import lombok.experimental.Accessors;
import static com.surprising.aeron.support.egress.ClusterServiceEgress.NO_SESSION_ID;

/** 交易输入环：单生产者（Cluster 回调线程）到单消费者（Owner）的原位待办命令环。移除槽本身不等于归还命令的解码租约。 */
@Accessors(fluent = true, chain = false)
public final class OwnerIngressRing {
    public static final int CAPACITY = 2048;
    private static final int MASK = CAPACITY - 1;
    private final Entry[] entries = new Entry[CAPACITY];
    private volatile long producedEntries;
    private volatile long consumedEntries;

    public OwnerIngressRing() {
        for (int i = 0; i < entries.length; i++) entries[i] = new Entry();
    }

    public boolean offer(CoreMessage command, long sessionId, long timestamp, long position,
                         CommandFingerprint fingerprint) {
        if (producedEntries - consumedEntries >= CAPACITY) return false;
        Entry entry = entries[(int) producedEntries & MASK];
        entry.command = command;
        entry.sessionId = sessionId;
        entry.timestamp = timestamp;
        entry.position = position;
        entry.fingerprint = fingerprint;
        entry.ownerObserved = false;
        producedEntries++;
        return true;
    }

    public Entry first() {
        if (consumedEntries >= producedEntries) return null;
        return entries[(int) consumedEntries & MASK];
    }

    public int size() { return (int) Math.max(0L, producedEntries - consumedEntries); }

    public void remove() {
        CoreGuards.rejectStateIf(consumedEntries >= producedEntries, "empty owner ingress");
        Entry entry = entries[(int) consumedEntries & MASK];
        entry.clear();
        consumedEntries++;
    }

    public void discard() {
        Entry entry;
        while ((entry = first()) != null) {
            CoreMessage command = entry.command;
            remove();
            if (command != null) command.releaseDecoderSlot();
        }
    }

    /** 可复用输入条目。 */
    public static final class Entry {
        @Getter
        CoreMessage command;

        @Getter
        long sessionId = NO_SESSION_ID;

        long timestamp, position;

        @Getter @Setter
        boolean ownerObserved;

        @Getter
        CommandFingerprint fingerprint;

        private void clear() {
            command = null;
            fingerprint = null;
            ownerObserved = false;
            sessionId = NO_SESSION_ID;
            timestamp = position = 0;
        }

        public long timestamp() { return timestamp; }
        public long position() { return position; }
    }
}
