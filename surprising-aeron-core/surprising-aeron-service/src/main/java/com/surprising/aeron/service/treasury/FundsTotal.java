package com.surprising.aeron.service.treasury;

import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.service.settlement.TradeSettlementPosting;
import java.util.Arrays;

/** 单命令或单项结算独占的原语资金变化缓冲。按资产、所有者类别、所有者编号和子账合并有符号金额，同键抵消为零就移除。跨线程消费必须先通过完成标记交接所有权，清空只重置有效长度并保留容量。 */
public final class FundsTotal {
    private static final TradeSettlementPosting.OwnerKind[] OWNER_KINDS =
            TradeSettlementPosting.OwnerKind.values();
    private static final TradeSettlementPosting.Subledger[] SUBLEDGERS =
            TradeSettlementPosting.Subledger.values();
    private int[] assetIds;
    private byte[] ownerKinds;
    private long[] ownerIds;
    private byte[] subledgers;
    private long[] units;
    private int size;

    public FundsTotal() {
        this(16);
    }

    public FundsTotal(int capacity) {
        int initialCapacity = Math.max(1, capacity);
        assetIds = new int[initialCapacity];
        ownerKinds = new byte[initialCapacity];
        ownerIds = new long[initialCapacity];
        subledgers = new byte[initialCapacity];
        units = new long[initialCapacity];
    }

    public void add(
            int assetId,
            TradeSettlementPosting.OwnerKind ownerKind,
            long ownerId,
            TradeSettlementPosting.Subledger subledger,
            long deltaUnits) {
        if (deltaUnits == 0) return;
        CoreGuards.rejectIf(
                assetId < 0 || ownerKind == null || subledger == null,
                "invalid runtime funds posting");
        byte ownerKindCode = (byte) ownerKind.ordinal();
        byte subledgerCode = (byte) subledger.ordinal();
        for (int index = 0; index < size; index++) {
            if (assetIds[index] != assetId
                    || ownerKinds[index] != ownerKindCode
                    || ownerIds[index] != ownerId
                    || subledgers[index] != subledgerCode) continue;
            long merged = Math.addExact(units[index], deltaUnits);
            if (merged == 0) removeAt(index);
            else units[index] = merged;
            return;
        }
        ensureCapacity(size + 1);
        assetIds[size] = assetId;
        ownerKinds[size] = ownerKindCode;
        ownerIds[size] = ownerId;
        subledgers[size] = subledgerCode;
        units[size] = deltaUnits;
        size++;
    }

    public void add(FundsTotal other) {
        if (other == null) return;
        for (int index = 0; index < other.size; index++) {
            add(
                    other.assetIds[index],
                    OWNER_KINDS[other.ownerKinds[index]],
                    other.ownerIds[index],
                    SUBLEDGERS[other.subledgers[index]],
                    other.units[index]);
        }
    }

    public void requireConserved(boolean externalAdjustment) {
        if (externalAdjustment) return;
        for (int index = 0; index < size; index++) {
            int assetId = assetIds[index];
            boolean first = true;
            for (int previous = 0; previous < index; previous++) {
                if (assetIds[previous] == assetId) {
                    first = false;
                    break;
                }
            }
            if (!first) continue;
            long total = 0;
            for (int posting = index; posting < size; posting++) {
                if (assetIds[posting] == assetId) total = Math.addExact(total, units[posting]);
            }
            if (total != 0)
                throw new IllegalArgumentException(
                        "runtime funds delta is not conserved for asset " + assetId);
        }
    }

    public void clear() {
        size = 0;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    private void removeAt(int index) {
        int last = --size;
        if (index == last) return;
        assetIds[index] = assetIds[last];
        ownerKinds[index] = ownerKinds[last];
        ownerIds[index] = ownerIds[last];
        subledgers[index] = subledgers[last];
        units[index] = units[last];
    }

    private void ensureCapacity(int required) {
        if (required <= assetIds.length) return;
        int capacity = Math.max(required, Math.multiplyExact(assetIds.length, 2));
        assetIds = Arrays.copyOf(assetIds, capacity);
        ownerKinds = Arrays.copyOf(ownerKinds, capacity);
        ownerIds = Arrays.copyOf(ownerIds, capacity);
        subledgers = Arrays.copyOf(subledgers, capacity);
        units = Arrays.copyOf(units, capacity);
    }
}
