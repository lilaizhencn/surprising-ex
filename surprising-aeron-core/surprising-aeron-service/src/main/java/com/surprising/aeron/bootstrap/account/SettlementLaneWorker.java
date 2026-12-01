package com.surprising.aeron.bootstrap.account;

import com.surprising.aeron.service.order.ReplaceOrderCheckEvent;
import com.surprising.aeron.service.order.*;

import com.surprising.aeron.config.TradingCpuAffinity;
import com.surprising.aeron.service.account.AccountLaneCommand;
import com.surprising.aeron.service.account.AccountPartition;
import com.surprising.aeron.service.settlement.TradeSettlement;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import lombok.Getter;
import lombok.experimental.Accessors;
import lombok.extern.slf4j.Slf4j;

/** 启动与账户执行步骤：为一个账户 Lane 建立实际工作线程，合并单 Owner 控制邮箱、独立准入邮箱及各 Matcher 分片独占生产的结算环。 */
@Slf4j
@Accessors(fluent = true, chain = false)
public final class SettlementLaneWorker implements AutoCloseable {
    private static final int BUSY_SPIN_YIELD_THRESHOLD = 1024;

    private volatile long requestedHandoff;
    private volatile long completedHandoff;
    private volatile long resumedHandoff;

    private final java.util.function.Consumer<Throwable> failurePublisher;
    private final AccountLaneCommand[] commands;
    private final AccountLaneCommand[] orderCheckCommands;
    private final MatcherSettlementRing[] matcherSettlementRings;
    private final int indexMask;
    private final int orderCheckIndexMask;
    private final AccountPartition lane;
    @Getter
    private final Thread thread;
    private final PaddedSequence producerSequence = new PaddedSequence();
    private final PaddedSequence consumerSequence = new PaddedSequence();
    private long cachedConsumerSequence;
    private final PaddedSequence orderCheckProducerSequence = new PaddedSequence();
    private final PaddedSequence orderCheckConsumerSequence = new PaddedSequence();
    private long cachedOrderCheckConsumerSequence;
    private volatile boolean started;
    private volatile boolean running = true;
    private volatile boolean parked;
    private volatile boolean parkOnIdle;

    public void setParkOnIdle(boolean parkOnIdle) { this.parkOnIdle = parkOnIdle; }
    @Getter
    private volatile Throwable failure;
    public SettlementLaneWorker(String role, AccountPartition lane, int requestedCapacity) {
        this(role, lane, requestedCapacity, ignored -> { });
    }

    public SettlementLaneWorker(String role, AccountPartition lane, int requestedCapacity,
                         java.util.function.Consumer<Throwable> failurePublisher) {
        this(role, lane, requestedCapacity, failurePublisher, 1);
    }

    public SettlementLaneWorker(String role, AccountPartition lane, int requestedCapacity,
                         java.util.function.Consumer<Throwable> failurePublisher,
                         int matcherShardCount) {
        this(role, lane, requestedCapacity, failurePublisher, matcherShardCount, TradingCpuAffinity.disabled());
    }

    public SettlementLaneWorker(String role, AccountPartition lane, int requestedCapacity,
            java.util.function.Consumer<Throwable> failurePublisher, int matcherShardCount,
            TradingCpuAffinity affinity) {
        this.failurePublisher = java.util.Objects.requireNonNull(failurePublisher);
        if (role == null || role.isBlank() || lane == null || requestedCapacity <= 0 || matcherShardCount <= 0) {
            throw new IllegalArgumentException("invalid settlement lane worker");
        }
        int capacity = 1;
        while (capacity < requestedCapacity) capacity = Math.multiplyExact(capacity, 2);
        commands = new AccountLaneCommand[capacity];
        orderCheckCommands = new AccountLaneCommand[capacity];
        matcherSettlementRings = new MatcherSettlementRing[matcherShardCount];
        for (int shard = 0; shard < matcherShardCount; shard++)
            matcherSettlementRings[shard] = new MatcherSettlementRing(capacity);
        indexMask = capacity - 1;
        orderCheckIndexMask = capacity - 1;
        this.lane = lane;
        thread = new LaneThread("core-" + role + "-lane-" + lane.laneId(), () -> run(affinity), lane);
        lane.bindWorker(thread);
        thread.start();
        while (!started && failure == null) Thread.onSpinWait();
        assertHealthy();
    }

    private final AccountLaneCommand handoffCommand = lane -> {
        lane.releaseOwnerForHandoff();
        completedHandoff = requestedHandoff;
    };

    public void requestHandoff(long epoch) { requestedHandoff = epoch; submit(handoffCommand); }
    public boolean handoffReady(long epoch) { return completedHandoff == epoch; }
    public void resumeHandoff(long epoch) { resumedHandoff = epoch; }

    public long submit(AccountLaneCommand command) {
        if (command == null) throw new IllegalArgumentException("settlement command is required");
        assertHealthy();
        if (!running) throw new RejectedExecutionException("settlement lane is closed");
        long next = producerSequence.value;
        if (next - cachedConsumerSequence >= commands.length) {
            cachedConsumerSequence = consumerSequence.value;
            if (next - cachedConsumerSequence >= commands.length) {
                throw new RejectedExecutionException("settlement lane queue is full");
            }
        }
        if (depth() >= commands.length) throw new RejectedExecutionException("settlement lane queue is full");
        commands[(int) next & indexMask] = command;
        producerSequence.value = next + 1;
        if (parked) java.util.concurrent.locks.LockSupport.unpark(thread);
        return next + 1;
    }

    public long submitOrderCheck(AccountLaneCommand command) {
        if (command == null) throw new IllegalArgumentException("admission command is required");
        assertHealthy();
        if (!running) throw new RejectedExecutionException("settlement lane is closed");
        long next = orderCheckProducerSequence.value;
        if (next - cachedOrderCheckConsumerSequence >= orderCheckCommands.length) {
            cachedOrderCheckConsumerSequence = orderCheckConsumerSequence.value;
            if (next - cachedOrderCheckConsumerSequence >= orderCheckCommands.length) {
                throw new RejectedExecutionException("settlement lane admission queue is full");
            }
        }
        orderCheckCommands[(int) next & orderCheckIndexMask] = command;
        orderCheckProducerSequence.value = next + 1;
        if (parked) java.util.concurrent.locks.LockSupport.unpark(thread);
        return next + 1;
    }

    public long publishMatcherSettlement(int matcherShard, TradeSettlement event) {
        if (event == null || !event.readyForLane() || matcherShard < 0 || matcherShard >= matcherSettlementRings.length)
            throw new IllegalArgumentException("invalid Matcher settlement publication");
        assertHealthy();
        if (!running) throw new RejectedExecutionException("settlement lane is closed");
        MatcherSettlementRing ring = matcherSettlementRings[matcherShard];
        while (ring.isFull()) {
            assertHealthy();
            if (!running) throw new RejectedExecutionException("settlement lane is closed");
            Thread.onSpinWait();
        }
        long position = ring.publish(event);
        if (parked) java.util.concurrent.locks.LockSupport.unpark(thread);
        return position + 1;
    }

    public int depth() {
        long direct = 0;
        for (MatcherSettlementRing ring : matcherSettlementRings) direct += ring.depth();
        return Math.toIntExact((producerSequence.value - consumerSequence.value)
                + (orderCheckProducerSequence.value - orderCheckConsumerSequence.value) + direct);
    }

    public int metricsQueueCapacity() {
        int capacity = Math.addExact(commands.length, orderCheckCommands.length);
        for (MatcherSettlementRing ring : matcherSettlementRings) capacity = Math.addExact(capacity, ring.events.length);
        return capacity;
    }

    public boolean hasCapacity() { return running && failure == null && depth() < commands.length; }

    private void run(TradingCpuAffinity configuration) {
        long next = consumerSequence.value;
        long cachedProducerSeq = producerSequence.value;
        long orderCheckNext = orderCheckConsumerSequence.value;
        long cachedOrderCheckProducerSeq = orderCheckProducerSequence.value;
        try (var affinity = configuration.accountLane(lane.laneId())) {
            lane.assertOwner();
            started = true;
            long reboundHandoff = 0;
            int payloadWaitSpins = 0;
            this.parkOnIdle = this.parkOnIdle || (configuration != null && configuration.parkOnIdle());
            int idleSpins = 0;
            while (running || next < (cachedProducerSeq = producerSequence.value)
                    || orderCheckNext < (cachedOrderCheckProducerSeq = orderCheckProducerSequence.value)
                    || hasMatcherSettlementWork()) {
                if (completedHandoff > reboundHandoff) {
                    if (resumedHandoff < completedHandoff) {
                        if (!running) break;
                        Thread.onSpinWait();
                        continue;
                    }
                    lane.assertOwner();
                    reboundHandoff = completedHandoff;
                }
                // 普通队首尚在等 Matcher 或账本输入时， 不能因此停止检查能够完成后续准入的消息。
                if (orderCheckNext >= cachedOrderCheckProducerSeq) {
                    cachedOrderCheckProducerSeq = orderCheckProducerSequence.value;
                }
                if (orderCheckNext < cachedOrderCheckProducerSeq) {
                    int orderCheckIndex = (int) orderCheckNext & orderCheckIndexMask;
                    AccountLaneCommand orderCheck = orderCheckCommands[orderCheckIndex];
                    if (orderCheck == null) throw new IllegalStateException("admission publication gap");
                    if (ready(orderCheck)) {
                        idleSpins = 0;
                        orderCheckCommands[orderCheckIndex] = null;
                        orderCheckNext++;
                        orderCheckConsumerSequence.value = orderCheckNext;
                        execute(orderCheck);
                        payloadWaitSpins = 0;
                        continue;
                    }
                }
                // 交出账户后、Owner 归还之前， 工作线程不能继续消费 Matcher 环并修改账户。
                if (next >= cachedProducerSeq) cachedProducerSeq = producerSequence.value;
                TradeSettlement direct = peekMatcherSettlement();
                AccountLaneCommand main = next < cachedProducerSeq ? commands[(int) next & indexMask] : null;
                if (direct != null && shouldRunMatcherSettlement(direct, main)) {
                    idleSpins = 0;
                    pollMatcherSettlement(direct);
                    execute(direct);
                    payloadWaitSpins = 0;
                    continue;
                }
                if (next < cachedProducerSeq) {
                    int index = (int) next & indexMask;
                    AccountLaneCommand command = commands[index];
                    if (command == null) throw new IllegalStateException("settlement lane publication gap");
                    if (ready(command)) {
                        idleSpins = 0;
                        commands[index] = null;
                        next++;
                        consumerSequence.value = next;
                        execute(command);
                        payloadWaitSpins = 0;
                        continue;
                    }
                    if (!running) throw new IllegalStateException("Lane stopped before its matcher payload arrived");

                    backoffPayloadWait(payloadWaitSpins++);
                    continue;
                }
                if (parkOnIdle && idleSpins >= 1024) {
                    parked = true;
                    java.util.concurrent.locks.LockSupport.parkNanos(200_000L);
                    parked = false;
                } else {
                    idleSpins++;
                    Thread.onSpinWait();
                }
            }
        } catch (Throwable laneFailure) {
            failure = laneFailure;
            running = false;
            started = true;
            try { failurePublisher.accept(laneFailure); }
            catch (Throwable reportingFailure) {
                if (reportingFailure != laneFailure) laneFailure.addSuppressed(reportingFailure);
            }
        } finally {
            lane.releaseOwnerForHandoff();
        }
    }

    private void backoffPayloadWait(int spins) {
        if (spins < BUSY_SPIN_YIELD_THRESHOLD) {
            Thread.onSpinWait();
        } else Thread.yield();
    }

    private void execute(AccountLaneCommand command) { command.execute(lane); }

    public void assertHealthy() {
        Throwable laneFailure = failure;
        if (laneFailure instanceof RuntimeException runtimeFailure) throw runtimeFailure;
        if (laneFailure instanceof Error error) throw error;
        if (laneFailure != null) throw new IllegalStateException("account lane failed", laneFailure);
    }

    private static boolean ready(Object command) {
        return command instanceof TradeSettlement event ? event.readyForLane()
                : ((AccountLaneCommand) command).accountReady();
    }

    public boolean hasOrderCheckCapacity() {
        assertHealthy();
        return running && orderCheckProducerSequence.value - orderCheckConsumerSequence.value < orderCheckCommands.length;
    }

    private TradeSettlement peekMatcherSettlement() {
        TradeSettlement selected = null;
        long selectedSequence = Long.MAX_VALUE;
        for (MatcherSettlementRing ring : matcherSettlementRings) {
            TradeSettlement candidate = ring.peek();
            if (candidate == null) continue;
            long sequence = candidate.coreSequence();
            if (selected == null || sequence < selectedSequence) {
                selected = candidate;
                selectedSequence = sequence;
            }
        }
        return selected;
    }

    private boolean hasMatcherSettlementWork() {
        for (MatcherSettlementRing ring : matcherSettlementRings) {
            if (ring.depth() != 0) return true;
        }
        return false;
    }

    private void pollMatcherSettlement(TradeSettlement expected) {
        for (MatcherSettlementRing ring : matcherSettlementRings) {
            if (ring.peek() == expected) {
                ring.poll();
                return;
            }
        }
        throw new IllegalStateException("Matcher settlement publication disappeared");
    }

    private static boolean shouldRunMatcherSettlement(TradeSettlement direct, AccountLaneCommand main) {
        if (main == null) return true;
        long mainSequence = commandSequence(main);
        if (mainSequence == 0) return false;
        if (!ready(main)) return false;
        return direct.coreSequence() < mainSequence;
    }

    private static long commandSequence(AccountLaneCommand command) {
        if (command instanceof TradeSettlement event) return event.coreSequence();
        if (command instanceof com.surprising.aeron.service.core.change.AccountPartitionCommit event)
            return event.coreSequence();
        if (command instanceof com.surprising.aeron.service.order.PlaceBatchCheckEvent event)
            return event.coreSequence();
        if (command instanceof com.surprising.aeron.service.order.ReplaceOrderCheckEvent event)
            return event.coreSequence();
        return 0;
    }

    @Override
    public void close() {
        running = false;
        boolean interrupted = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.isAlive() && System.nanoTime() < deadline) {
            try {
                thread.join(10);
            } catch (InterruptedException exception) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        if (thread.isAlive()) throw new IllegalStateException("settlement lane did not stop");
        assertHealthy();
    }

    /** 保存邮箱跨线程可见的单调位置值游标槽。 */
    private static final class PaddedSequence {
        protected volatile long value;
    }

    /** 一个 Matcher 到一个账户 Lane 的固定引用环，双方各自推进游标。 */
    private static final class MatcherSettlementRing {
        protected volatile long producerPosition;
        protected long cachedConsumerPosition;
        protected volatile long consumerPosition;
        protected long cachedProducerPosition;

        private static final java.lang.invoke.VarHandle CONSUMER_POSITION_VH;
        static {
            try {
                CONSUMER_POSITION_VH = java.lang.invoke.MethodHandles.lookup()
                        .findVarHandle(MatcherSettlementRing.class, "consumerPosition", long.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        private final TradeSettlement[] events;
        private final int mask;

        MatcherSettlementRing(int capacity) {
            events = new TradeSettlement[capacity];
            mask = capacity - 1;
        }

        boolean isFull() {
            long position = producerPosition;
            if (position - cachedConsumerPosition >= events.length) {
                cachedConsumerPosition = consumerPosition;
                return position - cachedConsumerPosition >= events.length;
            }
            return false;
        }

        long publish(TradeSettlement event) {
            long position = producerPosition;
            if (position - cachedConsumerPosition >= events.length) {
                cachedConsumerPosition = consumerPosition;
                if (position - cachedConsumerPosition >= events.length) {
                    throw new RejectedExecutionException("Matcher settlement ring is full");
                }
            }
            int index = (int) position & mask;
            if (events[index] != null) throw new IllegalStateException("Matcher settlement ring slot was not released");
            events[index] = event;
            producerPosition = position + 1;
            return position;
        }

        TradeSettlement peek() {
            long position = consumerPosition;
            if (position >= cachedProducerPosition) {
                cachedProducerPosition = producerPosition;
                if (position >= cachedProducerPosition) return null;
            }
            return events[(int) position & mask];
        }

        void poll() {
            long position = consumerPosition;
            int index = (int) position & mask;
            if (position >= cachedProducerPosition) {
                cachedProducerPosition = producerPosition;
                if (position >= cachedProducerPosition) {
                    throw new IllegalStateException("Matcher settlement ring is empty");
                }
            }
            if (events[index] == null) throw new IllegalStateException("Matcher settlement ring is empty");
            events[index] = null;
            CONSUMER_POSITION_VH.setRelease(this, position + 1);
        }

        long depth() { return Math.max(0L, producerPosition - consumerPosition); }
    }
}
