package com.surprising.realtime.provider.export.repository;

import com.surprising.aeron.protocol.CoreOrderStateView;
import com.surprising.aeron.protocol.CoreProtocolModels.CoreTradeFeeObservation;
import com.surprising.jdbc.JdbcRows;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Persist exact differences of committed order fees; never recompute a fee from notional or rate.
 */
@Repository
@ConditionalOnProperty(
        prefix = "surprising.trade-export",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class CommittedFeeRepository {
    private final JdbcClient jdbc;

    public CommittedFeeRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void baseline(ProductLine product, CoreTradeFeeObservation value) {
        jdbc.sql(
                        "INSERT INTO"
                            + " trade_fee_progress(product_line,order_id,cluster_position,cumulative_fee_units)"
                            + " VALUES(?,?,?,?) ON CONFLICT DO NOTHING")
                .params(
                        JdbcRows.enumName(product),
                        value.orderId(),
                        value.clusterPosition(),
                        value.cumulativeFeeUnits())
                .update();
    }

    public void observe(
            ProductLine product, CoreTradeFeeObservation value, CoreOrderStateView baseline) {
        var previous =
                jdbc.sql(
                                "SELECT cluster_position,cumulative_fee_units FROM"
                                    + " trade_fee_progress WHERE product_line=? AND order_id=? FOR"
                                    + " UPDATE")
                        .params(JdbcRows.enumName(product), value.orderId())
                        .query()
                        .listOfRows();
        long priorPosition =
                previous.isEmpty()
                        ? (baseline == null ? 0 : baseline.clusterPosition())
                        : ((Number) previous.getFirst().get("cluster_position")).longValue();
        long priorFee =
                previous.isEmpty()
                        ? (baseline == null ? 0 : baseline.cumulativeFeeUnits())
                        : ((Number) previous.getFirst().get("cumulative_fee_units")).longValue();
        if (priorPosition >= value.clusterPosition()) {
            Guards.rejectStateIf(
                    priorPosition == value.clusterPosition()
                            && priorFee != value.cumulativeFeeUnits(),
                    "conflicting committed fee observation");
            return;
        }
        long delta = Math.subtractExact(value.cumulativeFeeUnits(), priorFee);
        if (delta != 0) {
            jdbc.sql(
                            """
                            INSERT INTO trade_fee_facts(product_line,order_id,user_id,instrument_id,asset,fee_units,cumulative_fee_units,cluster_position,occurred_at)
                            VALUES(?,?,?,?,?,?,?,?,?)\
                            """)
                    .params(
                            JdbcRows.enumName(product),
                            value.orderId(),
                            value.userId(),
                            value.instrumentId(),
                            value.asset(),
                            delta,
                            value.cumulativeFeeUnits(),
                            value.clusterPosition(),
                            JdbcRows.timestamp(Instant.ofEpochMilli(value.occurredAt())))
                    .update();
        }
        jdbc.sql(
                        """
                        INSERT INTO trade_fee_progress(product_line,order_id,cluster_position,cumulative_fee_units) VALUES(?,?,?,?)
                        ON CONFLICT(product_line,order_id) DO UPDATE SET cluster_position=EXCLUDED.cluster_position,cumulative_fee_units=EXCLUDED.cumulative_fee_units\
                        """)
                .params(
                        JdbcRows.enumName(product),
                        value.orderId(),
                        value.clusterPosition(),
                        value.cumulativeFeeUnits())
                .update();
    }
}
