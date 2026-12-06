package com.surprising.realtime.provider.export.service;

import com.surprising.aeron.protocol.CoreProtocolModels.CoreAlgoOrderView;
import com.surprising.product.api.ProductLine;
import com.surprising.realtime.provider.export.repository.*;
import com.surprising.trading.api.utils.Guards;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.transaction.support.TransactionTemplate;

/** Rebuildable algo read state; invoked only by the committed replay export worker. */
@org.springframework.stereotype.Service
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        prefix = "surprising.trade-export",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class CommittedAlgoProjectionService {
    private final TransactionTemplate transaction;
    private final CommittedAlgoRepository algoRows;

    public CommittedAlgoProjectionService(
            CommittedAlgoRepository algoRows,
            @org.springframework.beans.factory.annotation.Qualifier(
                            "committedProjectionTransactions")
                    TransactionTemplate transaction) {
        this.algoRows = algoRows;
        this.transaction = transaction;
    }

    /** Caller owns the transaction shared with order changes and the visibility watermark. */
    public void persist(ProductLine product, List<CoreAlgoOrderView> changes, long sequence) {
        var latest = new LinkedHashMap<Long, CoreAlgoOrderView>();
        for (var value : changes) {
            Guards.rejectIf(
                    value.userId() <= 0
                            || value.algoOrderId() <= 0
                            || value.revision() <= 0
                            || value.createdAtEpochMillis() <= 0
                            || value.updatedAtEpochMillis() <= 0
                            || value.statusCode() < 0
                            || value.statusCode() > 5,
                    "invalid committed algo state");
            var previous = latest.put(value.algoOrderId(), value);
            if (previous != null
                    && (previous.userId() != value.userId()
                            || !previous.clientAlgoOrderId().equals(value.clientAlgoOrderId())
                            || !previous.instrumentId().equals(value.instrumentId())
                            || previous.revision() > value.revision()))
                throw new IllegalStateException("conflicting committed algo batch");
        }
        algoRows.persist(product, latest.values(), sequence);
    }
}
