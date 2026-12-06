package com.surprising.aeron.service.result;

import static com.surprising.aeron.service.core.TradingCore.*;
import static com.surprising.aeron.service.core.TradingCore.Limits.*;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.ResponseStatus;
import com.surprising.aeron.service.core.TradingCore;
import com.surprising.aeron.service.snapshot.SectionedCoreSnapshotCodec;
import java.util.*;
import lombok.Getter;
import lombok.experimental.Accessors;

/** 交易步骤 5–6：Owner 独占的近期命令结果账本，按 UUID 保存指纹、原终态和响应字节，用于重复命令及结果查询。条数和协议字节都有上限，替换保留原顺序。 */
@Accessors(fluent = true, chain = false)
public final class CommandResultLog {
    private static final int TABLE_CAPACITY = 512;
    private static final int TABLE_MASK = TABLE_CAPACITY - 1;
    private static final int RETENTION_CAPACITY = 256;
    private final long[] commandIdMost = new long[TABLE_CAPACITY];
    private final long[] commandIdLeast = new long[TABLE_CAPACITY];
    private final StoredResult[] results = new StoredResult[TABLE_CAPACITY];
    private final StoredResult[] recordRing = new StoredResult[TABLE_CAPACITY];
    private final int[] freeRecordSlots = new int[TABLE_CAPACITY];
    private int freeRecordCount;
    private final int[] retentionSlots = new int[RETENTION_CAPACITY];
    private final int[] retentionPositions = new int[TABLE_CAPACITY];
    private final ResponseSlotPool responseSlotPool;
    private int retentionHead;
    private int retentionTail;
    private int size;
    private long commandResultBytes;
    private long nextResultRetentionSequence;

    public CommandResultLog(LinkedHashMap<UUID, StoredResult> results) {
        this(results, null);
    }

    public CommandResultLog(
            LinkedHashMap<UUID, StoredResult> results, ResponseSlotPool responseSlotPool) {
        this.responseSlotPool = responseSlotPool;
        for (int index = 0; index < TABLE_CAPACITY; index++) {
            recordRing[index] = new StoredResult(index);
            freeRecordSlots[index] = index;
        }
        freeRecordCount = TABLE_CAPACITY;
        java.util.Arrays.fill(retentionPositions, -1);
        CoreGuards.rejectIf(
                results == null || results.size() > MAX_IDEMPOTENCY_RESULTS,
                "invalid result ledger");
        for (Map.Entry<UUID, StoredResult> entry : results.entrySet())
            put(entry.getKey(), entry.getValue());
        commandResultBytes = commandResultLogBytes(results);
        nextResultRetentionSequence = nextRetentionSequence(results);
    }

    public boolean isEmpty() {
        return size == 0;
    }

    public StoredResult get(long most, long least) {
        if (size == 0) return null;
        return results[locate(most, least)];
    }

    public StoredResult get(UUID id) {
        if (id == null) return null;
        return get(id.getMostSignificantBits(), id.getLeastSignificantBits());
    }

    public CoreResponse duplicateResponse(
            StoredResult duplicate, CommandFingerprint fingerprint, long appliedCommandCount) {
        if (!duplicate.fingerprint.equals(fingerprint)) {
            return new CoreResponse(
                    ResponseStatus.REJECTED,
                    ResponseStatus.REJECTED,
                    CoreResultCode.IDEMPOTENCY_CONFLICT,
                    appliedCommandCount,
                    EMPTY_RESPONSE_DATA);
        }
        if (responseSlotPool != null) responseSlotPool.retain(duplicate.responseDataUnsafe());
        return CoreResponse.owned(
                ResponseStatus.DUPLICATE,
                duplicate.status(),
                duplicate.resultCode(),
                duplicate.appliedCommandCount(),
                duplicate.responseDataUnsafe(),
                duplicate.responseDataOffsetUnsafe(),
                duplicate.responseDataLength());
    }

    public Map<UUID, StoredResult> entries() {
        ArrayList<Integer> slots = new ArrayList<>(size);
        for (int slot = 0; slot < TABLE_CAPACITY; slot++)
            if (results[slot] != null) slots.add(slot);
        slots.sort(Comparator.comparingLong(slot -> results[slot].retentionSequence()));
        LinkedHashMap<UUID, StoredResult> snapshot = new LinkedHashMap<>(Math.max(4, size * 2));
        for (int slot : slots)
            snapshot.put(new UUID(commandIdMost[slot], commandIdLeast[slot]), results[slot]);
        return Collections.unmodifiableMap(snapshot);
    }

    static long commandResultLogBytes(Map<UUID, StoredResult> results) {
        long bytes = 0;
        for (Map.Entry<UUID, StoredResult> entry : results.entrySet()) {
            bytes = Math.addExact(bytes, resultEntryBytes(entry.getValue()));
        }
        return bytes;
    }

    static long resultEntryBytes(StoredResult result) {
        return Math.addExact(
                SectionedCoreSnapshotCodec.RESULT_FIXED_LENGTH, result.responseDataLength());
    }

    static long nextRetentionSequence(Map<UUID, StoredResult> results) {
        long next = 1;
        for (StoredResult result : results.values()) {
            next = Math.max(next, Math.incrementExact(result.retentionSequence()));
        }
        return next;
    }

    public static void validateResultLedger(Map<UUID, StoredResult> results) {
        CoreGuards.rejectIf(
                results == null || results.size() > MAX_IDEMPOTENCY_RESULTS,
                "invalid result ledger count");
        long bytes = commandResultLogBytes(results);
        long previousRetentionSequence = 0;
        for (Map.Entry<UUID, StoredResult> entry : results.entrySet()) {
            CoreGuards.rejectIf(
                    entry.getKey() == null
                            || entry.getValue() == null
                            || entry.getValue().retentionSequence() <= previousRetentionSequence,
                    "invalid result ledger retention metadata");
            previousRetentionSequence = entry.getValue().retentionSequence();
        }
        CoreGuards.rejectIf(bytes > MAX_RESULT_LEDGER_BYTES, "result ledger exceeds byte bound");
    }

    public void storeOwnedResult(
            UUID commandId,
            CommandFingerprint fingerprint,
            ResponseStatus status,
            CoreResultCode resultCode,
            long appliedCommandCount,
            byte[] responseData) {
        java.util.Objects.requireNonNull(commandId, "command id");
        storeOwnedResult(
                commandId.getMostSignificantBits(),
                commandId.getLeastSignificantBits(),
                fingerprint,
                status,
                resultCode,
                appliedCommandCount,
                responseData,
                0,
                responseData == null ? 0 : responseData.length);
    }

    public void storeOwnedResult(
            long commandIdMsb,
            long commandIdLsb,
            CommandFingerprint fingerprint,
            ResponseStatus status,
            CoreResultCode resultCode,
            long appliedCommandCount,
            byte[] responseData) {
        storeOwnedResult(
                commandIdMsb,
                commandIdLsb,
                fingerprint,
                status,
                resultCode,
                appliedCommandCount,
                responseData,
                0,
                responseData == null ? 0 : responseData.length);
    }

    public void storeOwnedResult(
            long commandIdMsb,
            long commandIdLsb,
            CommandFingerprint fingerprint,
            ResponseStatus status,
            CoreResultCode resultCode,
            long appliedCommandCount,
            byte[] responseData,
            int responseOffset,
            int responseLength) {
        if (responseData == null) {
            responseData = TradingCore.EMPTY_RESPONSE_DATA;
            responseOffset = 0;
            responseLength = 0;
        } else if (responseOffset < 0
                || responseLength < 0
                || responseOffset > responseData.length - responseLength) {
            throw new IllegalArgumentException("invalid result response slice");
        }
        long resultBytes =
                Math.addExact(SectionedCoreSnapshotCodec.RESULT_FIXED_LENGTH, responseLength);
        CoreGuards.rejectIf(
                resultBytes > MAX_RESULT_LEDGER_BYTES, "result ledger entry exceeds byte bound");
        int slot = locate(commandIdMsb, commandIdLsb);
        StoredResult previous = results[slot];
        long retentionSequence =
                previous == null ? nextResultRetentionSequence : previous.retentionSequence();
        byte[] previousResponse = previous == null ? null : previous.responseDataUnsafe();
        long previousBytes = previous == null ? 0 : resultEntryBytes(previous);
        CoreGuards.rejectStateIf(freeRecordCount == 0, "result commit ring is full");
        // 方法返回后，Owner 命令或输出队列仍持有终态响应。
        // 账本另持一份池引用，避免淘汰结果时覆盖尚未完成发送的响应字节。
        if (responseSlotPool != null) {
            if (previous != null && previousResponse == responseData) {
                responseSlotPool.retain(responseData);
            } else responseSlotPool.retainLedger(responseData);
        }
        StoredResult retained = recordRing[freeRecordSlots[--freeRecordCount]];
        retained.set(
                fingerprint,
                status,
                resultCode,
                appliedCommandCount,
                responseData,
                responseOffset,
                responseLength,
                retentionSequence,
                true);
        long nextSequence =
                previous == null
                        ? Math.incrementExact(nextResultRetentionSequence)
                        : nextResultRetentionSequence;
        if (previous == null) {
            commandIdMost[slot] = commandIdMsb;
            commandIdLeast[slot] = commandIdLsb;
            enqueueRetentionSlot(slot);
            size++;
        } else if (responseSlotPool != null && previousResponse != responseData) {
            responseSlotPool.releaseLedger(previousResponse);
        }
        if (previous != null) freeRecordSlots[freeRecordCount++] = previous.ringSlot;
        results[slot] = retained;
        nextResultRetentionSequence = nextSequence;
        commandResultBytes = Math.addExact(commandResultBytes - previousBytes, resultBytes);
        while (size > MAX_IDEMPOTENCY_RESULTS || commandResultBytes > MAX_RESULT_LEDGER_BYTES) {
            int oldest = oldestSlot(commandIdMsb, commandIdLsb);
            CoreGuards.rejectStateIf(oldest < 0, "result ledger protected entry exceeds bound");
            commandResultBytes =
                    Math.subtractExact(commandResultBytes, resultEntryBytes(results[oldest]));
            remove(oldest);
        }
    }

    private void put(UUID id, StoredResult value) {
        int slot = locate(id.getMostSignificantBits(), id.getLeastSignificantBits());
        CoreGuards.rejectStateIf(freeRecordCount == 0, "result commit ring is full");
        StoredResult retained = recordRing[freeRecordSlots[--freeRecordCount]];
        retained.copyFrom(value);
        commandIdMost[slot] = id.getMostSignificantBits();
        commandIdLeast[slot] = id.getLeastSignificantBits();
        results[slot] = retained;
        enqueueRetentionSlot(slot);
        size++;
    }

    private int locate(long most, long least) {
        int slot = hash(most, least);
        while (results[slot] != null) {
            if (commandIdMost[slot] == most && commandIdLeast[slot] == least) return slot;
            slot = (slot + 1) & TABLE_MASK;
        }
        return slot;
    }

    private int oldestSlot(long protectedMost, long protectedLeast) {
        for (int offset = 0;
                offset < RETENTION_CAPACITY && retentionHead + offset < retentionTail;
                offset++) {
            int slot = retentionSlots[(retentionHead + offset) & (RETENTION_CAPACITY - 1)];
            if (slot < 0 || results[slot] == null) continue;
            if (commandIdMost[slot] == protectedMost && commandIdLeast[slot] == protectedLeast)
                continue;
            return slot;
        }
        return -1;
    }

    private void remove(int slot) {
        StoredResult removed = results[slot];
        if (responseSlotPool != null && removed != null)
            responseSlotPool.releaseLedger(removed.responseDataUnsafe());
        int position = retentionPositions[slot];
        retentionSlots[position & (RETENTION_CAPACITY - 1)] = -1;
        retentionPositions[slot] = -1;
        size--;
        int hole = slot;
        for (int next = (hole + 1) & TABLE_MASK;
                results[next] != null;
                next = (next + 1) & TABLE_MASK) {
            int home = hash(commandIdMost[next], commandIdLeast[next]);
            if (((hole - home) & TABLE_MASK) < ((next - home) & TABLE_MASK)) {
                commandIdMost[hole] = commandIdMost[next];
                commandIdLeast[hole] = commandIdLeast[next];
                results[hole] = results[next];
                int movedPosition = retentionPositions[next];
                retentionPositions[hole] = movedPosition;
                retentionSlots[movedPosition & (RETENTION_CAPACITY - 1)] = hole;
                hole = next;
            }
        }
        results[hole] = null;
        retentionPositions[hole] = -1;
        freeRecordSlots[freeRecordCount++] = removed.ringSlot;
        advanceRetentionHead();
    }

    private void enqueueRetentionSlot(int slot) {
        advanceRetentionHead();
        if (retentionTail - retentionHead >= RETENTION_CAPACITY) compactRetentionQueue();
        int position = retentionTail++;
        retentionSlots[position & (RETENTION_CAPACITY - 1)] = slot;
        retentionPositions[slot] = position;
    }

    private void advanceRetentionHead() {
        while (retentionHead < retentionTail
                && retentionSlots[retentionHead & (RETENTION_CAPACITY - 1)] < 0) {
            retentionHead++;
        }
    }

    private void compactRetentionQueue() {
        int count = 0;
        int pending = retentionTail - retentionHead;
        for (int offset = 0; offset < pending; offset++) {
            int slot = retentionSlots[(retentionHead + offset) & (RETENTION_CAPACITY - 1)];
            if (slot < 0) continue;
            int position = retentionHead + count++;
            retentionSlots[position & (RETENTION_CAPACITY - 1)] = slot;
            retentionPositions[slot] = position;
        }
        retentionTail = retentionHead + count;
    }

    private static int hash(long most, long least) {
        long value = most * 0x9E3779B97F4A7C15L + least;
        value ^= value >>> 33;
        value *= 0xC2B2AE3D27D4EB4FL;
        return (int) (value ^ (value >>> 32)) & TABLE_MASK;
    }

    /** 一条命令的结果描述，记录指纹、原终态、有效响应切片及保留顺序。 */
    public static final class StoredResult {
        private final int ringSlot;
        private CommandFingerprint fingerprint;
        private CommandFingerprint fingerprintSlot;
        @Getter private ResponseStatus status;
        @Getter private CoreResultCode resultCode;
        @Getter private long appliedCommandCount;
        private byte[] responseData;
        private int responseOffset;
        private int responseLength;
        @Getter private long retentionSequence;

        private StoredResult(int ringSlot) {
            this.ringSlot = ringSlot;
            fingerprint = null;
            status = null;
            resultCode = null;
            responseData = TradingCore.EMPTY_RESPONSE_DATA;
        }

        public StoredResult(
                CommandFingerprint fingerprint,
                ResponseStatus status,
                CoreResultCode resultCode,
                long appliedCommandCount,
                byte[] responseData,
                long retentionSequence) {
            this(
                    fingerprint,
                    status,
                    resultCode,
                    appliedCommandCount,
                    responseData,
                    retentionSequence,
                    false);
        }

        public StoredResult(
                CommandFingerprint fingerprint,
                ResponseStatus status,
                CoreResultCode resultCode,
                long appliedCommandCount,
                byte[] responseData,
                long retentionSequence,
                boolean ownedResponseData) {
            this(
                    fingerprint,
                    status,
                    resultCode,
                    appliedCommandCount,
                    responseData,
                    0,
                    responseData == null ? 0 : responseData.length,
                    retentionSequence,
                    ownedResponseData);
        }

        public StoredResult(
                CommandFingerprint fingerprint,
                ResponseStatus status,
                CoreResultCode resultCode,
                long appliedCommandCount,
                byte[] responseData,
                int responseOffset,
                int responseLength,
                long retentionSequence,
                boolean ownedResponseData) {
            this.ringSlot = -1;
            if (fingerprint == null
                    || status == null
                    || resultCode == null
                    || appliedCommandCount < 0
                    || retentionSequence < 0
                    || responseOffset < 0
                    || responseLength < 0
                    || responseData == null && (responseOffset != 0 || responseLength != 0)
                    || responseData != null
                            && responseOffset > responseData.length - responseLength) {
                throw new IllegalArgumentException("invalid stored result");
            }
            set(
                    fingerprint,
                    status,
                    resultCode,
                    appliedCommandCount,
                    responseData,
                    responseOffset,
                    responseLength,
                    retentionSequence,
                    ownedResponseData);
        }

        private void set(
                CommandFingerprint fingerprint,
                ResponseStatus status,
                CoreResultCode resultCode,
                long appliedCommandCount,
                byte[] responseData,
                int responseOffset,
                int responseLength,
                long retentionSequence,
                boolean ownedResponseData) {
            if (fingerprint == null
                    || status == null
                    || resultCode == null
                    || appliedCommandCount < 0
                    || retentionSequence < 0
                    || responseOffset < 0
                    || responseLength < 0
                    || responseData == null && (responseOffset != 0 || responseLength != 0)
                    || responseData != null
                            && responseOffset > responseData.length - responseLength) {
                throw new IllegalArgumentException("invalid stored result");
            }
            this.fingerprint =
                    fingerprint.isSlotValue()
                            ? (fingerprintSlot = fingerprint.copyIntoSlot(fingerprintSlot))
                            : fingerprint;
            this.status = status;
            this.resultCode = resultCode;
            this.appliedCommandCount = appliedCommandCount;
            byte[] normalized =
                    responseData == null ? TradingCore.EMPTY_RESPONSE_DATA : responseData;
            if (normalized == TradingCore.EMPTY_RESPONSE_DATA || responseLength == 0) {
                this.responseData = TradingCore.EMPTY_RESPONSE_DATA;
                this.responseOffset = 0;
                this.responseLength = 0;
            } else if (ownedResponseData) {
                this.responseData = normalized;
                this.responseOffset = responseOffset;
                this.responseLength = responseLength;
            } else {
                this.responseData =
                        java.util.Arrays.copyOfRange(
                                normalized, responseOffset, responseOffset + responseLength);
                this.responseOffset = 0;
                this.responseLength = responseLength;
            }
            this.retentionSequence = retentionSequence;
        }

        private void copyFrom(StoredResult other) {
            set(
                    other.fingerprint,
                    other.status,
                    other.resultCode,
                    other.appliedCommandCount,
                    other.responseData,
                    other.responseOffset,
                    other.responseLength,
                    other.retentionSequence,
                    true);
        }

        public CommandFingerprint fingerprint() {
            return fingerprint.immutableValue();
        }

        public byte[] responseDataUnsafe() {
            return responseData;
        }

        public int responseDataOffsetUnsafe() {
            return responseOffset;
        }

        public int responseDataLength() {
            return responseLength;
        }

        public byte[] responseData() {
            return responseLength == 0
                    ? TradingCore.EMPTY_RESPONSE_DATA
                    : java.util.Arrays.copyOfRange(
                            responseData, responseOffset, responseOffset + responseLength);
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof StoredResult result)) return false;
            return appliedCommandCount == result.appliedCommandCount
                    && retentionSequence == result.retentionSequence
                    && fingerprint.equals(result.fingerprint)
                    && status == result.status
                    && resultCode == result.resultCode
                    && responseBytesEqual(result);
        }

        @Override
        public int hashCode() {
            int hash =
                    java.util.Objects.hash(
                            fingerprint,
                            status,
                            resultCode,
                            appliedCommandCount,
                            retentionSequence);
            int responseHash = 1;
            for (int index = responseOffset; index < responseOffset + responseLength; index++)
                responseHash = 31 * responseHash + responseData[index];
            return 31 * hash + responseHash;
        }

        private boolean responseBytesEqual(StoredResult other) {
            if (responseLength != other.responseLength) return false;
            for (int index = 0; index < responseLength; index++) {
                if (responseData[responseOffset + index]
                        != other.responseData[other.responseOffset + index]) return false;
            }
            return true;
        }
    }
}
