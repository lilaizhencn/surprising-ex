package com.surprising.aeron.client;

import com.surprising.aeron.protocol.CoreGuards;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * Single producer/consumer, bounded staging. Only commit makes a whole callback visible to the
 * sender.
 */
public final class RealtimeOutbox {
    private final byte[][] slots;
    private final int mask;
    private final int maxBytes;
    private volatile long head;
    private volatile long tail;
    private long cachedHead;
    private long staged;
    private long stagedBytes;
    private long publishedBytes;
    private volatile long consumedBytes;
    private long cachedConsumedBytes;
    private boolean failed;
    private boolean active;
    // Only the single consumer publishes this while waiting; the producer never waits.
    private volatile Thread waitingConsumer;
    private final LongAdder dropped = new LongAdder();

    public RealtimeOutbox(int capacity, int maxBytes) {
        CoreGuards.rejectIf(capacity < 2 || maxBytes < 64, "invalid realtime capacity");
        slots = new byte[capacity][];
        mask = (capacity & (capacity - 1)) == 0 ? capacity - 1 : -1;
        this.maxBytes = maxBytes;
    }

    public void begin() {
        CoreGuards.rejectStateIf(active, "realtime batch already active");
        staged = tail;
        stagedBytes = 0;
        failed = false;
        active = true;
    }

    public boolean stage(byte[] bytes) {
        CoreGuards.rejectStateIf(!active, "no realtime batch");
        if (failed) return false;
        if (bytes == null) {
            failed = true;
            dropped.increment();
            return false;
        }
        if (staged - cachedHead >= slots.length) {
            cachedHead = head;
            if (staged - cachedHead >= slots.length) {
                failed = true;
                dropped.increment();
                return false;
            }
        }
        long availableBytes = maxBytes - (publishedBytes - cachedConsumedBytes) - stagedBytes;
        if (bytes.length > availableBytes) {
            cachedConsumedBytes = consumedBytes;
            availableBytes = maxBytes - (publishedBytes - cachedConsumedBytes) - stagedBytes;
            if (bytes.length > availableBytes) {
                failed = true;
                dropped.increment();
                return false;
            }
        }
        int index = mask >= 0 ? (int) (staged & mask) : (int) (staged % slots.length);
        slots[index] = bytes;
        staged++;
        stagedBytes += bytes.length;
        return true;
    }

    public void commit() {
        if (!active) return;
        if (failed) {
            abort();
            return;
        }
        publishedBytes += stagedBytes;
        tail = staged;
        active = false;
        Thread consumer = waitingConsumer;
        if (consumer != null && head != tail) LockSupport.unpark(consumer);
    }

    public void abort() {
        if (!active) return;
        for (long i = tail; i < staged; i++) {
            int index = mask >= 0 ? (int) (i & mask) : (int) (i % slots.length);
            slots[index] = null;
        }
        staged = tail;
        active = false;
    }

    public byte[] poll() {
        long h = head;
        if (h == tail) return null;
        int index = mask >= 0 ? (int) (h & mask) : (int) (h % slots.length);
        byte[] bytes = slots[index];
        slots[index] = null;
        consumedBytes += bytes.length;
        head = h + 1;
        return bytes;
    }

    void awaitData(long timeoutNanos) {
        if (head != tail) return;
        waitingConsumer = Thread.currentThread();
        try {
            if (head == tail) LockSupport.parkNanos(this, timeoutNanos);
        } finally {
            waitingConsumer = null;
        }
    }

    public boolean active() {
        return active && !failed;
    }

    public long droppedBatches() {
        return dropped.sum();
    }

    public long size() {
        return tail - head;
    }
}
