package com.surprising.aeron.service.snapshot.state;

import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.support.collection.ImmutableLongArrayList;
import java.util.List;

/** 一个账户 Lane 的恢复元数据和用户成员列表，保存修订号、应用/提交序号及两种本地哈希。它不包含用户余额、订单或持仓明细，账户实体仍由交易状态快照恢复。 */
public record AccountLaneSnapshot(
        int laneId,
        long revision,
        long appliedSequence,
        long committedSequence,
        long localStateHash,
        long localFundsHash,
        List<Long> userIds) {
    public AccountLaneSnapshot {
        CoreGuards.rejectIf(
                laneId < 0
                        || laneId >= Long.SIZE
                        || revision < 0
                        || appliedSequence < committedSequence
                        || committedSequence < 0
                        || localStateHash == 0
                        || localFundsHash == 0
                        || userIds == null,
                "invalid account lane snapshot");
        int size = userIds.size();
        if (size == 0) {
            userIds = List.of();
        } else if (size == 1) {
            Long single = userIds.getFirst();
            CoreGuards.rejectIf(single == null || single <= 0, "invalid account lane snapshot");
            userIds = List.of(single);
        } else {
            long[] array = new long[size];
            for (int i = 0; i < size; i++) {
                Long val = userIds.get(i);
                CoreGuards.rejectIf(val == null || val <= 0, "invalid account lane snapshot");
                array[i] = val;
            }
            java.util.Arrays.sort(array);
            for (int i = 1; i < size; i++) {
                CoreGuards.rejectIf(array[i] == array[i - 1], "duplicate account lane user");
            }
            userIds = ImmutableLongArrayList.takeOwnership(array);
        }
    }
}
