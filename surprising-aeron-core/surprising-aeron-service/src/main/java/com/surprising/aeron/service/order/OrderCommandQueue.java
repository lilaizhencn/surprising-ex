package com.surprising.aeron.service.order;

import static com.surprising.aeron.support.egress.ClusterServiceEgress.NO_SESSION_ID;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.support.ingress.OwnerIngressRing;
import java.util.UUID;
import java.util.function.Consumer;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import lombok.experimental.Accessors;
import org.eclipse.collections.impl.map.mutable.primitive.LongIntHashMap;

@Accessors(fluent = true, chain = false)
public final class OrderCommandQueue {
    private final int[] nextSlots;
    private final int[] previousSlots;
    private final int[] submissionShards;
    private final int[] nextSubmissionSlots;
    private final int[] previousSubmissionSlots;
    private final int[] submissionHeads;
    private final int[] submissionTails;
    private final CommandIdIndex entriesByCommandId;
    private final LongIntHashMap pendingByUser;
    @Getter private final OrderCommandQueue.Pool contexts;
    private final int mask;
    private int head = -1;
    private int tail = -1;
    private int ledgerDispatchHead = -1;
    @Getter private int size;
    @Getter private long dispatchRevision;

    public void progressChanged() {
        dispatchRevision++;
    }

    public OrderCommandQueue(int requestedCapacity, int matcherShardCount) {
        CoreGuards.rejectIf(
                requestedCapacity <= 0 || requestedCapacity > 1 << 30,
                "pending matching capacity must be positive");
        CoreGuards.rejectIf(matcherShardCount <= 0, "matcher shard count must be positive");
        int capacity = 1;
        while (capacity < requestedCapacity) capacity <<= 1;
        nextSlots = new int[capacity];
        previousSlots = new int[capacity];
        submissionShards = new int[capacity];
        nextSubmissionSlots = new int[capacity];
        previousSubmissionSlots = new int[capacity];
        submissionHeads = new int[matcherShardCount];
        submissionTails = new int[matcherShardCount];
        java.util.Arrays.fill(nextSlots, -1);
        java.util.Arrays.fill(previousSlots, -1);
        java.util.Arrays.fill(submissionShards, -1);
        java.util.Arrays.fill(nextSubmissionSlots, -1);
        java.util.Arrays.fill(previousSubmissionSlots, -1);
        java.util.Arrays.fill(submissionHeads, -1);
        java.util.Arrays.fill(submissionTails, -1);
        mask = capacity - 1;
        contexts = new OrderCommandQueue.Pool(capacity);
        entriesByCommandId = new CommandIdIndex(capacity);
        pendingByUser = new LongIntHashMap(capacity);
    }

    void put(OrderCommand pending) {
        CoreGuards.rejectIf(pending == null, "pending matching is required");
        int index = slot(pending.sequence());
        OrderCommand existing = pendingAt(index);
        if (existing != null && linked(index)) {
            CoreGuards.rejectStateIf(
                    existing.sequence() != pending.sequence(),
                    "pending matching sequence window is full");
            requireAvailableCommandId(pending, existing);
            removeIndexes(existing);
            CoreGuards.rejectStateIf(
                    contexts.required(pending.sequence()) != pending,
                    "command must use its claimed slot");
            addIndexes(pending);
            progressChanged();
            return;
        }
        CoreGuards.rejectStateIf(size == contexts.capacity(), "pending matching ring is full");
        requireAvailableCommandId(pending, null);
        OrderCommand context =
                contexts.claimed(pending.sequence())
                        ? contexts.required(pending.sequence())
                        : contexts.claim(pending.sequence());
        CoreGuards.rejectStateIf(context != pending, "command must use its claimed slot");
        previousSlots[index] = tail;
        nextSlots[index] = -1;
        if (tail == -1) head = index;
        else nextSlots[tail] = index;
        tail = index;
        if (ledgerDispatchHead == -1) ledgerDispatchHead = index;
        addIndexes(pending);
        size++;
        progressChanged();
    }

    OrderCommand acquire(
            long sequence,
            OrderCommand.Operation operation,
            CoreMessage command,
            com.surprising.aeron.protocol.CommandFingerprint fingerprint,
            java.util.List<Long> preMatchingCancellationOrderIds,
            DecodedOrderCommand decodedCommand,
            ReplaceOrderCheck orderCheck) {
        OrderCommand context = contexts.claim(sequence);
        OrderCommand pending =
                context.initialize(
                        sequence,
                        operation,
                        command,
                        fingerprint,
                        preMatchingCancellationOrderIds,
                        decodedCommand,
                        orderCheck);
        CoreGuards.rejectStateIf(context != pending, "command must use its claimed slot");
        return pending;
    }

    public OrderCommand get(long sequence) {
        int index = slot(sequence);
        if (!linked(index)) return null;
        OrderCommand pending = pendingAt(index);
        return pending != null && pending.sequence() == sequence ? pending : null;
    }

    void discardPrepared(long sequence) {
        int index = slot(sequence);
        CoreGuards.rejectStateIf(linked(index), "cannot discard linked pending matching");
        if (contexts.claimed(sequence)) contexts.discard(sequence);
    }

    public boolean contains(long sequence) {
        return get(sequence) != null;
    }

    OrderCommand remove(long sequence) {
        int entryIndex = indexOf(sequence);
        if (entryIndex < 0) return null;
        OrderCommand removed = pendingAt(entryIndex);
        CoreGuards.rejectStateIf(
                removed == null || removed.sequence() != sequence,
                "pending matching order is corrupted");
        int previous = previousSlots[entryIndex];
        int next = nextSlots[entryIndex];
        if (ledgerDispatchHead == entryIndex) ledgerDispatchHead = next;
        if (previous == -1) head = next;
        else nextSlots[previous] = next;
        if (next == -1) tail = previous;
        else previousSlots[next] = previous;
        previousSlots[entryIndex] = -1;
        nextSlots[entryIndex] = -1;
        removeFromSubmissionOrder(entryIndex);
        removeIndexes(removed);
        size--;
        progressChanged();
        if (contexts.claimed(sequence)) {
            OrderCommand context = contexts.required(sequence);
            if (context.complete()) contexts.release(sequence);
            else contexts.discard(sequence);
        }
        return removed;
    }

    public long firstSequence() {
        return head == -1 ? 0 : pendingAt(head).sequence();
    }

    public OrderCommand head() {
        return head < 0 ? null : pendingAt(head);
    }

    public OrderCommand ledgerDispatchHead() {
        return ledgerDispatchHead < 0 ? null : pendingAt(ledgerDispatchHead);
    }

    public void completeLedgerDispatch(long sequence) {
        CoreGuards.rejectStateIf(
                ledgerDispatchHead < 0 || pendingAt(ledgerDispatchHead).sequence() != sequence,
                "Ledger settlement dispatch is out of order");
        ledgerDispatchHead = nextSlots[ledgerDispatchHead];
    }

    void registerSubmission(long sequence, int matcherShard) {
        CoreGuards.rejectIf(
                matcherShard < 0 || matcherShard >= submissionHeads.length,
                "invalid matcher shard");
        int index = indexOf(sequence);
        CoreGuards.rejectStateIf(index < 0, "pending matching sequence is missing");
        int registeredShard = submissionShards[index];
        if (registeredShard == matcherShard) return;
        CoreGuards.rejectStateIf(registeredShard >= 0, "matching submission shard changed");
        int tailSlot = submissionTails[matcherShard];
        submissionShards[index] = matcherShard;
        previousSubmissionSlots[index] = tailSlot;
        nextSubmissionSlots[index] = -1;
        if (tailSlot < 0) submissionHeads[matcherShard] = index;
        else nextSubmissionSlots[tailSlot] = index;
        submissionTails[matcherShard] = index;
        progressChanged();
    }

    boolean isSubmissionHead(long sequence, int matcherShard) {
        int index = indexOf(sequence);
        return index >= 0 && submissionHeads[matcherShard] == index;
    }

    int submissionShard(long sequence) {
        int index = indexOf(sequence);
        return index < 0 ? -1 : submissionShards[index];
    }

    OrderCommand submissionHead(int matcherShard) {
        int index = submissionHeads[matcherShard];
        return index < 0 ? null : pendingAt(index);
    }

    OrderCommand firstDeferred() {
        for (int index = head; index >= 0; index = nextSlots[index]) {
            OrderCommand pending = pendingAt(index);
            if (pending != null && pending.deferredMatching()) return pending;
        }
        return null;
    }

    public boolean hasDeferred() {
        return firstDeferred() != null;
    }

    int deferredCount() {
        int count = 0;
        for (int index = head; index >= 0; index = nextSlots[index]) {
            OrderCommand pending = pendingAt(index);
            if (pending != null && pending.deferredMatching()) count++;
        }
        return count;
    }

    void completeSubmission(long sequence) {
        int index = indexOf(sequence);
        if (index >= 0) removeFromSubmissionOrder(index);
    }

    public OrderCommand findByCommandId(long msb, long lsb) {
        return entriesByCommandId.get(msb, lsb);
    }

    public OrderCommand findByCommandId(UUID commandId) {
        return commandId == null ? null : entriesByCommandId.get(commandId);
    }

    public boolean hasUser(long userId) {
        return userId > 0 && pendingByUser.get(userId) > 0;
    }

    boolean hasEarlierUser(long sequence, long userId) {
        if (sequence <= 0 || userId <= 0 || pendingByUser.get(userId) <= 1) return false;
        for (int slot = head; slot != -1; slot = nextSlots[slot]) {
            OrderCommand pending = pendingAt(slot);
            if (pending == null || pending.sequence() >= sequence) return false;
            if (pending.command().header().userId() == userId) return true;
        }
        return false;
    }

    void forEach(Consumer<OrderCommand> consumer) {
        for (int slot = head; slot != -1; slot = nextSlots[slot]) {
            OrderCommand pending = pendingAt(slot);
            if (pending != null) consumer.accept(pending);
        }
    }

    public void clear() {
        while (size != 0) remove(firstSequence());
    }

    private void addIndexes(OrderCommand pending) {
        var header = pending.command().header();
        entriesByCommandId.put(header.commandIdMsb(), header.commandIdLsb(), pending);
        long userId = header.userId();
        if (userId > 0) pendingByUser.addToValue(userId, 1);
    }

    private void removeIndexes(OrderCommand pending) {
        var header = pending.command().header();
        entriesByCommandId.remove(header.commandIdMsb(), header.commandIdLsb(), pending);
        long userId = header.userId();
        if (userId <= 0) return;
        int remaining = pendingByUser.addToValue(userId, -1);
        if (remaining == 0) pendingByUser.removeKey(userId);
        else if (remaining < 0)
            throw new IllegalStateException("pending matching user count underflow");
    }

    private void removeFromSubmissionOrder(int index) {
        int shard = submissionShards[index];
        if (shard < 0) return;
        int previous = previousSubmissionSlots[index];
        int next = nextSubmissionSlots[index];
        if (previous < 0) submissionHeads[shard] = next;
        else nextSubmissionSlots[previous] = next;
        if (next < 0) submissionTails[shard] = previous;
        else previousSubmissionSlots[next] = previous;
        submissionShards[index] = -1;
        previousSubmissionSlots[index] = -1;
        nextSubmissionSlots[index] = -1;
    }

    private void requireAvailableCommandId(OrderCommand pending, OrderCommand replaced) {
        var header = pending.command().header();
        OrderCommand duplicate =
                entriesByCommandId.get(header.commandIdMsb(), header.commandIdLsb());
        CoreGuards.rejectStateIf(
                duplicate != null && duplicate != replaced, "duplicate pending matching commandId");
    }

    private int indexOf(long sequence) {
        int index = slot(sequence);
        if (!linked(index)) return -1;
        OrderCommand pending = pendingAt(index);
        return pending != null && pending.sequence() == sequence ? index : -1;
    }

    private int slot(long sequence) {
        return (int) sequence & mask;
    }

    private boolean linked(int index) {
        return head == index || previousSlots[index] != -1 || nextSlots[index] != -1;
    }

    private OrderCommand pendingAt(int index) {
        OrderCommand context = contexts.contextAt(index);
        return context.coreSequence() == 0 || context.command() == null ? null : context;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    public int capacity() {
        return contexts.capacity();
    }

    public OrderCommand required(long sequence) {
        return contexts.required(sequence);
    }

    public boolean claimed(long sequence) {
        return contexts.claimed(sequence);
    }

    public int inFlight() {
        return contexts.inFlight();
    }

    public int highWaterMark() {
        return contexts.highWaterMark();
    }

    public static final class Pool {
        private final OrderCommand[] contexts;
        private final int mask;

        @Getter(value = AccessLevel.PACKAGE)
        private int inFlight;

        @Getter(value = AccessLevel.PACKAGE)
        private int highWaterMark;

        public Pool(int capacity) {
            CoreGuards.rejectIf(
                    capacity <= 0 || (capacity & (capacity - 1)) != 0,
                    "lane command context capacity must be a power of two");
            contexts = new OrderCommand[capacity];
            for (int index = 0; index < capacity; index++) contexts[index] = new OrderCommand();
            mask = capacity - 1;
        }

        OrderCommand claim(long coreSequence) {
            CoreGuards.rejectIf(coreSequence <= 0, "coreSequence must be positive");
            OrderCommand context = contexts[(int) coreSequence & mask];
            CoreGuards.rejectStateIf(context.claimed, "lane command context ring is full");
            context.coreSequence = coreSequence;
            context.claimed = true;
            inFlight++;
            highWaterMark = Math.max(highWaterMark, inFlight);
            return context;
        }

        public OrderCommand required(long coreSequence) {
            int slot = (int) coreSequence & mask;
            OrderCommand context = contexts[slot];
            if (!context.claimed || context.coreSequence != coreSequence) {
                throw new IllegalStateException(
                        "unknown lane command context sequence="
                                + coreSequence
                                + " slot="
                                + slot
                                + " actual="
                                + context.coreSequence
                                + " inFlight="
                                + inFlight
                                + " capacity="
                                + contexts.length);
            }
            return context;
        }

        OrderCommand contextAt(int slot) {
            return contexts[slot];
        }

        void release(long coreSequence) {
            OrderCommand context = required(coreSequence);
            if (!context.complete() || context.submittedMatcherShard() != -1)
                throw new IllegalStateException(
                        "incomplete lane command context complete="
                                + context.complete()
                                + " submittedMatcherShard="
                                + context.submittedMatcherShard()
                                + " matchingResult="
                                + (context.matchingResult() != null)
                                + " completedLaneMask="
                                + context.completedLaneMask()
                                + " expectedLaneMask="
                                + context.expectedLaneMask());
            context.clear();
            inFlight--;
        }

        public boolean claimed(long coreSequence) {
            OrderCommand slot = contexts[(int) coreSequence & mask];
            return slot.claimed && slot.coreSequence == coreSequence;
        }

        void discard(long coreSequence) {
            OrderCommand context = required(coreSequence);
            context.clear();
            inFlight--;
        }

        int capacity() {
            return contexts.length;
        }
    }

    static final class CommandIdIndex {
        private final long[] mostSignificantBits;
        private final long[] leastSignificantBits;
        private final OrderCommand[] values;
        private final int mask;
        private int size;

        CommandIdIndex(int expectedEntries) {
            CoreGuards.rejectIf(expectedEntries <= 0, "expected entries must be positive");
            int capacity = 1;
            while (capacity < expectedEntries * 2) capacity <<= 1;
            mostSignificantBits = new long[capacity];
            leastSignificantBits = new long[capacity];
            values = new OrderCommand[capacity];
            mask = capacity - 1;
        }

        OrderCommand get(long most, long least) {
            int index = index(most, least);
            while (values[index] != null) {
                if (mostSignificantBits[index] == most && leastSignificantBits[index] == least)
                    return values[index];
                index = (index + 1) & mask;
            }
            return null;
        }

        OrderCommand get(UUID commandId) {
            if (commandId == null) return null;
            return get(commandId.getMostSignificantBits(), commandId.getLeastSignificantBits());
        }

        void put(long most, long least, OrderCommand value) {
            CoreGuards.rejectIf(value == null, "command value is required");
            int index = index(most, least);
            while (values[index] != null) {
                if (mostSignificantBits[index] == most && leastSignificantBits[index] == least) {
                    values[index] = value;
                    return;
                }
                index = (index + 1) & mask;
            }
            mostSignificantBits[index] = most;
            leastSignificantBits[index] = least;
            values[index] = value;
            size++;
            CoreGuards.rejectStateIf(size * 2 > values.length, "pending command-id index is full");
        }

        void remove(long most, long least, OrderCommand expected) {
            int index = index(most, least);
            while (values[index] != null) {
                if (mostSignificantBits[index] == most && leastSignificantBits[index] == least) {
                    if (expected != null && values[index] != expected) return;
                    removeAt(index);
                    return;
                }
                index = (index + 1) & mask;
            }
        }

        private void removeAt(int removed) {
            values[removed] = null;
            mostSignificantBits[removed] = 0;
            leastSignificantBits[removed] = 0;
            size--;
            int index = (removed + 1) & mask;
            while (values[index] != null) {
                OrderCommand value = values[index];
                long most = mostSignificantBits[index];
                long least = leastSignificantBits[index];
                values[index] = null;
                mostSignificantBits[index] = 0;
                leastSignificantBits[index] = 0;
                size--;
                insert(most, least, value);
                index = (index + 1) & mask;
            }
        }

        private void insert(long most, long least, OrderCommand value) {
            int index = index(most, least);
            while (values[index] != null) index = (index + 1) & mask;
            mostSignificantBits[index] = most;
            leastSignificantBits[index] = least;
            values[index] = value;
            size++;
        }

        private int index(long most, long least) {
            long hash = most ^ Long.rotateLeft(least, 23);
            hash ^= hash >>> 33;
            hash *= 0xff51afd7ed558ccdl;
            hash ^= hash >>> 33;
            return (int) hash & mask;
        }
    }

    public static final class IngressWindow {
        public static final int DEFAULT_CAPACITY = 256;
        private static final int MAX_TRACKED_ORDER_IDS =
                Math.max(PlaceOrderBatchCommand.MAX_ORDERS, CancelOrderBatchCommand.MAX_ORDERS);
        private final Entry[] entries;
        private final int indexMask;
        private int head;
        @Getter private int size;
        private long headAbsSeq = 1L;
        private long tailAbsSeq;
        @Getter private long lastMatchingSequence;
        private long lastMatchingAbsSeq;
        private final org.eclipse.collections.impl.map.mutable.primitive.LongLongHashMap
                userLastAbsSeq;
        private org.eclipse.collections.impl.map.mutable.primitive.LongLongHashMap
                activeOrderLastAbsSeq;
        private org.eclipse.collections.impl.map.mutable.primitive.LongLongHashMap
                previousOrderLastAbsSeq;
        private final int orderIndexRotationThreshold;
        private long previousOrderMaxAbsSeq;
        private int activeOrderInserts;
        private long candidateUser;
        private long candidateUserLaneBit;
        private int candidateMatcherShard = -1;
        private boolean candidateRouted;
        private CoreMessage routedSource;
        private CoreMessage decodedSource;
        private DecodedOrderCommand decoded;
        private DecodedOrderCommand candidateDecoder = DecodedOrderCommand.commandSlot();

        public IngressWindow() {
            this(
                    com.surprising.aeron.config.CoreRuntimeConfiguration.standalone()
                            .ownerCommandWindow());
        }

        public IngressWindow(int capacity) {
            CoreGuards.rejectIf(
                    capacity < 64 || capacity > 4096 || Integer.bitCount(capacity) != 1,
                    "owner command window must be a power of two in [64,4096]");
            entries = new Entry[capacity];
            indexMask = capacity - 1;
            int userMapCapacity = Math.max(512, capacity << 1);
            int orderMapCapacity = Math.max(4096, capacity << 4);
            userLastAbsSeq =
                    new org.eclipse.collections.impl.map.mutable.primitive.LongLongHashMap(
                            userMapCapacity);
            activeOrderLastAbsSeq =
                    new org.eclipse.collections.impl.map.mutable.primitive.LongLongHashMap(
                            orderMapCapacity);
            previousOrderLastAbsSeq =
                    new org.eclipse.collections.impl.map.mutable.primitive.LongLongHashMap(
                            orderMapCapacity);
            orderIndexRotationThreshold = orderMapCapacity;
            for (int i = 0; i < entries.length; i++) entries[i] = new Entry();
        }

        public void resetCandidate(long userId) {
            candidateUser = userId;
            candidateUserLaneBit = 0;
            candidateMatcherShard = -1;
            candidateRouted = false;
            routedSource = null;
        }

        public void route(int matcherShard, long userLaneBit) {
            CoreGuards.rejectIf(
                    candidateUser <= 0 || matcherShard < 0 || userLaneBit == 0,
                    "invalid ingress route");
            routedSource = decodedSource;
            candidateMatcherShard = matcherShard;
            candidateUserLaneBit = userLaneBit;
            candidateRouted = true;
        }

        public int routeMatcherShard() {
            return candidateRouted ? candidateMatcherShard : -1;
        }

        public long routeUserLaneBit() {
            return candidateRouted ? candidateUserLaneBit : 0;
        }

        public int conflictingPrefixSize() {
            if (size == 0) return 0;
            int exactPrefix = exactOrderPrefix(0);
            long candidateUserId = candidateRouted ? candidateUser : 0;
            if (candidateUserId != 0) {
                long userAbsSeq = userLastAbsSeq.get(candidateUserId);
                if (userAbsSeq >= headAbsSeq) {
                    int userPrefix = (int) (userAbsSeq - headAbsSeq + 1L);
                    if (userPrefix > exactPrefix) return userPrefix;
                }
            }
            return exactPrefix;
        }

        private int exactOrderPrefix(int prefix) {
            if (routedSource == null
                    || routedSource != decodedSource
                    || decoded == null
                    || size == 0) return prefix;
            CoreMessageType type = decodedSource.header().messageType();
            switch (type) {
                case CANCEL_ORDER ->
                        prefix = maxOrderPrefix(prefix, decoded.cancelOrder().orderId());
                case CANCEL_ORDER_BATCH -> {
                    var orders = decoded.cancelOrderBatch().orders();
                    for (int i = 0, n = orders.size(); i < n; i++)
                        prefix = maxOrderPrefix(prefix, orders.get(i).orderId());
                }
                default -> {}
            }
            return prefix;
        }

        private int maxOrderPrefix(int prefix, long orderId) {
            if (orderId <= 0) return prefix;
            long orderAbsSeq = activeOrderLastAbsSeq.get(orderId);
            if (orderAbsSeq < headAbsSeq && previousOrderMaxAbsSeq >= headAbsSeq) {
                orderAbsSeq = previousOrderLastAbsSeq.get(orderId);
            }
            if (orderAbsSeq >= headAbsSeq)
                return Math.max(prefix, (int) (orderAbsSeq - headAbsSeq + 1L));
            return prefix;
        }

        public DecodedOrderCommand decoded(CoreMessage request) {
            if (decodedSource != request) {
                decodedSource = request;
                decoded = null;
            }
            if (decoded == null) {
                candidateDecoder.decodeInto(request);
                decoded = candidateDecoder;
            }
            return decoded;
        }

        public DecodedOrderCommand decodedIfPresent(CoreMessage request) {
            return decodedSource == request ? decoded : null;
        }

        public void releaseDecoded() {
            if (decoded == candidateDecoder) candidateDecoder.clearCommandSlot();
            if (routedSource == decodedSource) routedSource = null;
            decodedSource = null;
            decoded = null;
        }

        public void retainDecoded(CoreMessage pendingHead) {
            if (pendingHead == null || decodedSource != pendingHead) releaseDecoded();
        }

        public Entry add(long sessionId, CoreMessage request, long timestamp, long position) {
            CoreGuards.rejectStateIf(size == entries.length, "cluster command window is full");
            CoreGuards.rejectStateIf(!candidateRouted, "ingress route is missing");
            Entry entry = get(size++);
            long absSeq = ++tailAbsSeq;
            entry.absSeq = absSeq;
            entry.sessionId = sessionId;
            entry.request = request;
            entry.timestamp = timestamp;
            entry.position = position;
            int physical = (head + size - 1) & indexMask;
            userLastAbsSeq.put(candidateUser, absSeq);
            indexTrackedOrderIds(absSeq);
            if (decodedSource == request && decoded == candidateDecoder) {
                var spare = entry.decodedSlot;
                entry.decodedSlot = candidateDecoder;
                candidateDecoder = spare;
            }
            entry.physicalSlot = physical;
            return entry;
        }

        private void indexTrackedOrderIds(long absSeq) {
            if (routedSource == null || routedSource != decodedSource || decoded == null) return;
            if (activeOrderInserts >= orderIndexRotationThreshold
                    && headAbsSeq > previousOrderMaxAbsSeq) {
                previousOrderLastAbsSeq.clear();
                var swap = previousOrderLastAbsSeq;
                previousOrderLastAbsSeq = activeOrderLastAbsSeq;
                activeOrderLastAbsSeq = swap;
                previousOrderMaxAbsSeq = absSeq - 1L;
                activeOrderInserts = 0;
            }
            int count = 0;
            switch (decodedSource.header().messageType()) {
                case PLACE_ORDER ->
                        count = trackOrderId(absSeq, count, decoded.placeOrder().orderId());
                case CANCEL_ORDER ->
                        count = trackOrderId(absSeq, count, decoded.cancelOrder().orderId());
                case PLACE_ORDER_BATCH -> {
                    var orders = decoded.placeOrderBatch().orders();
                    for (int i = 0, n = orders.size(); i < n; i++) {
                        count = trackOrderId(absSeq, count, orders.get(i).orderId());
                    }
                }
                case CANCEL_ORDER_BATCH -> {
                    var orders = decoded.cancelOrderBatch().orders();
                    for (int i = 0, n = orders.size(); i < n; i++) {
                        count = trackOrderId(absSeq, count, orders.get(i).orderId());
                    }
                }
                default -> {}
            }
        }

        private int trackOrderId(long absSeq, int count, long orderId) {
            if (orderId <= 0) return count;
            CoreGuards.rejectIf(count >= MAX_TRACKED_ORDER_IDS, "too many tracked order IDs");
            activeOrderLastAbsSeq.put(orderId, absSeq);
            activeOrderInserts++;
            return count + 1;
        }

        public void bindSequence(Entry entry, long sequence) {
            CoreGuards.rejectIf(
                    entry == null || entry.physicalSlot < 0 || sequence < 0,
                    "invalid command window sequence binding");
            entry.sequence = sequence;
            if (sequence == 0) return;
            lastMatchingSequence = sequence;
            lastMatchingAbsSeq = entry.absSeq;
        }

        public int capacity() {
            return entries.length;
        }

        public Entry get(int index) {
            return entries[(head + index) & indexMask];
        }

        public void clear() {
            removePrefix(size);
            resetCandidate(0);
            releaseDecoded();
        }

        public void removePrefix(int count) {
            CoreGuards.rejectIf(count < 0 || count > size, "invalid window prefix");
            for (int i = 0; i < count; i++) {
                Entry entry = get(i);
                entry.decodedSlot.clearCommandSlot();
                entry.sessionId = NO_SESSION_ID;
                if (decodedSource == entry.request) releaseDecoded();
                if (entry.request != null) entry.request.releaseDecoderSlot();
                entry.request = null;
                entry.response = null;
                entry.sequence = entry.timestamp = entry.position = entry.absSeq = 0;
                entry.physicalSlot = -1;
            }
            head = (head + count) & indexMask;
            size -= count;
            headAbsSeq += count;
            if (lastMatchingAbsSeq < headAbsSeq) {
                lastMatchingSequence = 0;
                lastMatchingAbsSeq = 0;
            }
            if (size == 0 && userLastAbsSeq.size() > orderIndexRotationThreshold)
                userLastAbsSeq.clear();
        }

        /** 固定响应窗口条目，保存该请求的会话、序号、日志元数据和解码租约，退休后原位清理并复用，不是永久命令历史。 */
        public static final class Entry {
            private DecodedOrderCommand decodedSlot = DecodedOrderCommand.commandSlot();
            private long absSeq;
            public long sessionId = NO_SESSION_ID;
            public CoreMessage request;
            public CoreResponse response;
            public long sequence, timestamp, position;
            public int physicalSlot = -1;
        }
    }

    public static final class PipelineState {
        public static final int COMPLETION_BATCH_SIZE = 64;
        static final long COMMAND_TIMEOUT_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        @Getter private final OrderCommandQueue.IngressWindow commandWindow;

        public PipelineState() {
            this(
                    com.surprising.aeron.config.CoreRuntimeConfiguration.standalone()
                            .ownerCommandWindow());
        }

        public PipelineState(int commandWindowCapacity) {
            commandWindow = new OrderCommandQueue.IngressWindow(commandWindowCapacity);
        }

        @Getter private OwnerIngressRing.Entry activeControl;
        @Getter @Setter private CoreResponse controlResponse;
        private long matchingResponseSequence;
        @Getter private CoreResponse matchingResponse;
        @Getter private OrderCommandQueue.IngressWindow.Entry committingHead;
        @Getter private long progressDeadline;
        private CoreMessage blockedIngress;
        private OrderCommandQueue.IngressWindow.Entry blockedThrough;
        @Getter private long commandProgress;
        @Getter private int commandWindowHighWaterMark;

        public void reset() {
            commandWindow.clear();
            activeControl = null;
            controlResponse = null;
            matchingResponseSequence = 0;
            matchingResponse = null;
            committingHead = null;
            progressDeadline = 0;
            blockedIngress = null;
            blockedThrough = null;
            commandProgress = 0;
            commandWindowHighWaterMark = 0;
        }

        public void clearCommandContainers() {
            commandWindow.clear();
            activeControl = null;
            controlResponse = null;
            matchingResponseSequence = 0;
            matchingResponse = null;
            committingHead = null;
            progressDeadline = 0;
            blockedIngress = null;
            blockedThrough = null;
        }

        public boolean hasActiveControl() {
            return activeControl != null;
        }

        public void beginControl(OwnerIngressRing.Entry entry) {
            activeControl = entry;
            controlResponse = null;
            matchingResponseSequence = 0;
            matchingResponse = null;
        }

        public void rememberMatchingResponseSequence(long sequence) {
            matchingResponseSequence = sequence;
            matchingResponse = null;
        }

        public boolean hasMatchingResponseSequence() {
            return matchingResponseSequence != 0;
        }

        public void finishControl() {
            activeControl = null;
            controlResponse = null;
            matchingResponseSequence = 0;
            matchingResponse = null;
        }

        public void rememberBlockedIngress(CoreMessage request, int prefixSize) {
            CoreGuards.rejectIf(
                    prefixSize <= 0 || prefixSize > commandWindow.size(),
                    "invalid ingress dependency prefix");
            blockedIngress = request;
            blockedThrough = commandWindow.get(prefixSize - 1);
        }

        public void clearBlockedIngress() {
            blockedIngress = null;
            blockedThrough = null;
        }

        public boolean isIngressBlocked(CoreMessage request) {
            return request == blockedIngress && blockedThrough != null;
        }

        public void retainPendingPreparation(CoreMessage pending) {
            commandWindow.retainDecoded(pending);
            if (pending != blockedIngress || pending == null) clearBlockedIngress();
        }

        public void beginHeadCommit() {
            CoreGuards.rejectStateIf(
                    commandWindow.size() == 0 || committingHead != null,
                    "invalid command drain boundary");
            committingHead = commandWindow.get(0);
        }

        public boolean hasCommittingHead() {
            return committingHead != null;
        }

        public void startProgressDeadline() {
            progressDeadline = System.nanoTime() + COMMAND_TIMEOUT_NANOS;
        }

        public void finishHeadCommit() {
            CoreGuards.rejectStateIf(committingHead == null, "no command commit boundary");
            if (committingHead == blockedThrough) clearBlockedIngress();
            commandWindow.removePrefix(1);
            committingHead = null;
            commandProgress++;
        }

        public void completeControlMatching(long sequence, CoreResponse response) {
            CoreGuards.rejectStateIf(
                    commandWindow.size() != 0 || response == null,
                    "control completion requires an empty trading window and a response");
            if (sequence != matchingResponseSequence) return;
            CoreGuards.rejectStateIf(
                    matchingResponse != null, "duplicate control matching completion");
            matchingResponse = response;
        }

        public void recordOrderCheck() {
            commandProgress++;
            commandWindowHighWaterMark = Math.max(commandWindowHighWaterMark, commandWindow.size());
        }

        public void recordControlProgress() {
            commandProgress++;
        }

        public String terminationSummary() {
            return "highWaterMark="
                    + commandWindowHighWaterMark
                    + " pending="
                    + commandWindow.size();
        }
    }
}
