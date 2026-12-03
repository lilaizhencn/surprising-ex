package com.surprising.aeron.support.concurrent;

import com.surprising.aeron.protocol.CoreGuards;
/** 从一条账户 Lane 到 Owner 的预分配序号队列，双方各自独占生产或消费，按实际发布顺序交接正值 Core 序号。就绪提示与 Owner 唤醒由外层协议负责。 */
public final class LaneSequenceQueue {
    private final long[] sequences;
    private final int indexMask;
    private long consumerCursor, observedProducer;
    private final PaddedSequence producerSequence = new PaddedSequence();
    private final PaddedSequence consumerSequence = new PaddedSequence();

    public LaneSequenceQueue(int requestedCapacity) {
        CoreGuards.rejectIf(requestedCapacity <= 0, "ready queue capacity must be positive");
        int capacity = 1;
        while (capacity < requestedCapacity) capacity = Math.multiplyExact(capacity, 2);
        sequences = new long[capacity];
        indexMask = capacity - 1;
    }

    public void publish(long coreSequence) {
        CoreGuards.rejectIf(coreSequence <= 0, "core sequence must be positive");
        long next = producerSequence.value;
        CoreGuards.rejectStateIf(next - consumerSequence.value >= sequences.length, "lane sequence queue is full");
        sequences[(int) next & indexMask] = coreSequence;
        producerSequence.value = next + 1;
    }

    public long poll() {
        long next = consumerCursor;
        if (!hasPending()) return 0;
        int index = (int) next & indexMask;
        long coreSequence = sequences[index];
        CoreGuards.rejectStateIf(coreSequence <= 0, "lane sequence publication gap");
        sequences[index] = 0;
        consumerCursor = next + 1;
        consumerSequence.value = consumerCursor;
        return coreSequence;
    }

    private boolean hasPending() {
        if (consumerCursor < observedProducer) return true;
        observedProducer = producerSequence.value;
        return consumerCursor < observedProducer;
    }

    boolean hasCapacity() { return producerSequence.value - consumerSequence.value < sequences.length; }

    int capacity() { return sequences.length; }

    /** 保存已发布或已消费位置的 volatile 游标槽。 */
    private static final class PaddedSequence {
        protected volatile long value;
    }
}
