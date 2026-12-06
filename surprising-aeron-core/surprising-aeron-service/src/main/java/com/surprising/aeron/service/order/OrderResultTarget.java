package com.surprising.aeron.service.order;

import com.surprising.aeron.service.account.AccountPartition;
import com.surprising.aeron.service.core.change.AccountPartitionCommit;
import com.surprising.aeron.service.core.identity.IdIndex;

public interface OrderResultTarget {
    int resultCount();

    long resultOrderId(int index);

    long resultOriginalOrderId(int index);

    void resultOrder(int index, Order order, String instrumentId);

    default boolean captureUnchangedResults() {
        return false;
    }

    default boolean resultPrepared(int index) {
        return false;
    }

    void prepareResponse();

    default void matcherResult(int index, boolean accepted) {}

    byte[] preparedResponse();

    int preparedResponseLength();

    default boolean includeTerminalAfterImage() {
        return false;
    }

    static void capture(
            OrderResultTarget target,
            AccountPartitionCommit.Delta changes,
            IdIndex identities,
            AccountPartition lane) {
        for (int i = 0; i < target.resultCount(); i++) {
            long id = target.resultOrderId(i);
            long original = target.resultOriginalOrderId(i);
            if (!changes.orders().containsKey(id)
                    && (original == 0 || !changes.orders().containsKey(original))) continue;
            Order order = lane.order(id);
            if (target.includeTerminalAfterImage() && changes.orders().containsKey(id))
                order = changes.orders().get(id);
            if (order == null && original > 0) {
                order = lane.order(original);
                if (target.includeTerminalAfterImage() && changes.orders().containsKey(original))
                    order = changes.orders().get(original);
            }
            target.resultOrder(
                    i, order, order == null ? null : identities.instrumentId(order.symbolId()));
        }
        if (target.captureUnchangedResults()) captureUnchanged(target, identities, lane);
        target.prepareResponse();
    }

    static void captureUnchanged(
            OrderResultTarget target, IdIndex identities, AccountPartition lane) {
        for (int index = 0; index < target.resultCount(); index++) {
            if (target.resultPrepared(index)) continue;
            Order order = lane.order(target.resultOrderId(index));
            if (order == null) {
                long original = target.resultOriginalOrderId(index);
                if (original > 0) order = lane.order(original);
            }
            target.resultOrder(
                    index, order, order == null ? null : identities.instrumentId(order.symbolId()));
        }
    }

    static void captureFinal(OrderResultTarget target, IdIndex identities, AccountPartition lane) {
        for (int index = 0; index < target.resultCount(); index++) {
            Order order = lane.order(target.resultOrderId(index));
            long original = target.resultOriginalOrderId(index);
            if (order == null && original > 0) order = lane.order(original);
            target.resultOrder(
                    index, order, order == null ? null : identities.instrumentId(order.symbolId()));
        }
        target.prepareResponse();
    }
}
