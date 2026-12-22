package com.surprising.realtime.provider.export.repository;

import com.surprising.aeron.protocol.export.CoreExportModels.CommittedBalanceFlow;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.Guards;
import java.math.*;
import java.time.Instant;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只补齐 account_balance_adjustments；调用方与订单/回执/水位使用同一投影事务。 */
@Repository
@ConditionalOnProperty(
        prefix = "surprising.trade-export",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class CommittedBalanceAdjustmentRepository {
    private final JdbcClient jdbc;

    public CommittedBalanceAdjustmentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void persist(List<CommittedBalanceFlow> flows) {
        for (var flow : flows) {
            Guards.requireNonNull(flow.product(), "cross-product balance adjustment");
            if (flow.transfer() != null) continue;
            Guards.rejectIf(
                    flow.commandId() == null
                            || flow.userId() <= 0
                            || flow.asset() == null
                            || flow.occurredAt() <= 0
                            || flow.clusterPosition() <= 0,
                    "invalid committed balance adjustment");
            long amount = new BigInteger(flow.amountUnits()).longValueExact();
            var after = new BigInteger(flow.balanceAfterUnits());
            Guards.rejectIf(after.signum() < 0, "negative committed balance");
            var occurred = Instant.ofEpochMilli(flow.occurredAt());
            jdbc.sql(
                            """
                            UPDATE account_balance_adjustments SET balance_after_units = COALESCE(balance_after_units, ?), created_at = COALESCE(created_at, ?)
                             WHERE product_line = ? AND command_id = ? AND admin_user_id IS NOT NULL
                            RETURNING user_id, asset, amount_units, balance_after_units, created_at\
                            """)
                    .params(
                            new BigDecimal(after),
                            JdbcRows.timestamp(occurred),
                            JdbcRows.enumName(flow.product()),
                            flow.commandId())
                    .query(
                            (RowCallbackHandler)
                                    row -> {
                                        if (row.getLong("user_id") != flow.userId()
                                                || !row.getString("asset").equals(flow.asset())
                                                || row.getLong("amount_units") != amount
                                                || !row.getBigDecimal("balance_after_units")
                                                        .toBigIntegerExact()
                                                        .equals(after)
                                                || !row.getTimestamp("created_at")
                                                        .toInstant()
                                                        .equals(occurred))
                                            throw new IllegalStateException(
                                                    "conflicting committed balance adjustment");
                                    });
        }
    }
}
