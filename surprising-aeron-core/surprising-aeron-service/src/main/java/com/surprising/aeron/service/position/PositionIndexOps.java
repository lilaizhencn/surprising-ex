package com.surprising.aeron.service.position;

import com.surprising.aeron.service.account.AccountPartition;
import org.eclipse.collections.impl.list.mutable.primitive.LongArrayList;
import org.eclipse.collections.impl.map.mutable.primitive.LongObjectHashMap;

/** 持仓在 AccountPartition 内部的标的与用户暴露索引操作。 */
public final class PositionIndexOps {
    private PositionIndexOps() {}

    public static void replacePositionIndexes(
            AccountPartition lane, long positionKey, Position previous, Position replacement) {
        if (previous == null) {
            indexPosition(lane, positionKey, replacement);
            return;
        }
        if (previous.symbolId() == replacement.symbolId()
                && (previous.signedQuantitySteps() != 0)
                        == (replacement.signedQuantitySteps() != 0)) {
            return;
        }
        unindexOpenPosition(lane, positionKey, previous);
        indexOpenPosition(lane, positionKey, replacement);
    }

    public static void indexPosition(AccountPartition lane, long positionKey, Position position) {
        lane.indexPositionKey(position.userId(), positionKey);
        indexOpenPosition(lane, positionKey, position);
    }

    public static void indexOpenPosition(
            AccountPartition lane, long positionKey, Position position) {
        if (position.signedQuantitySteps() == 0) return;
        LongObjectHashMap<LongArrayList> byUser = lane.symbolPositionKeys(position.symbolId());
        if (byUser == null) {
            byUser = new LongObjectHashMap<>();
            lane.storeSymbolPositionKeys(position.symbolId(), byUser);
        }
        LongArrayList keys = byUser.get(position.userId());
        if (keys == null) {
            keys = new LongArrayList(2);
            byUser.put(position.userId(), keys);
        }
        int index = keys.binarySearch(positionKey);
        if (index < 0) keys.addAtIndex(-index - 1, positionKey);
    }

    public static void unindexPosition(AccountPartition lane, long positionKey, Position position) {
        lane.unindexPositionKey(position.userId(), positionKey);
        unindexOpenPosition(lane, positionKey, position);
    }

    public static void unindexOpenPosition(
            AccountPartition lane, long positionKey, long userId, int symbolId) {
        LongObjectHashMap<LongArrayList> byUser = lane.symbolPositionKeys(symbolId);
        LongArrayList keys = byUser == null ? null : byUser.get(userId);
        if (keys == null) return;
        int index = keys.binarySearch(positionKey);
        if (index < 0) return;
        keys.removeAtIndex(index);
        if (keys.isEmpty()) byUser.remove(userId);
        if (byUser.isEmpty()) lane.removeSymbolPositionKeys(symbolId);
    }

    public static void unindexOpenPosition(
            AccountPartition lane, long positionKey, Position position) {
        if (position.signedQuantitySteps() == 0) return;
        unindexOpenPosition(lane, positionKey, position.userId(), position.symbolId());
    }
}
