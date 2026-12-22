package com.surprising.realtime.provider.export.repository;

import com.surprising.aeron.protocol.*;
import com.surprising.jdbc.JdbcRows;
import com.surprising.product.api.ProductLine;
import com.surprising.realtime.provider.export.model.CommittedProjectionRows.OrderWrite;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 仅访问core_order_projection；只保存提交批给出的最新订单，不查询在线Core。 */
@Repository
@ConditionalOnProperty(
        prefix = "surprising.trade-export",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class CommittedOrderRepository {
    private static final String UPSERT =
            """
            INSERT INTO trading_orders (product_line,order_id,user_id,client_order_id,instrument_id,status,
               created_at_epoch_ms,updated_at_epoch_ms,cluster_position,order_revision,export_sequence,raw_order_state)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT (product_line,order_id) DO UPDATE SET
              client_order_id=EXCLUDED.client_order_id,status=EXCLUDED.status,updated_at_epoch_ms=EXCLUDED.updated_at_epoch_ms,
              cluster_position=EXCLUDED.cluster_position,order_revision=EXCLUDED.order_revision,
              export_sequence=EXCLUDED.export_sequence,raw_order_state=EXCLUDED.raw_order_state
            WHERE trading_orders.order_revision < EXCLUDED.order_revision\
            """;

    private final JdbcClient jdbc;
    private final JdbcTemplate batches;

    public CommittedOrderRepository(JdbcTemplate batches) {
        this.batches = batches;
        this.jdbc = JdbcClient.create(batches);
    }

    public List<Long> existingOrders(ProductLine product, List<Long> ids) {
        var args = new ArrayList<Object>(ids.size() + 1);
        args.add(product.name());
        args.addAll(ids);
        return jdbc.sql(
                        "SELECT order_id FROM trading_orders WHERE product_line=? AND order_id IN ("
                                + String.join(",", Collections.nCopies(ids.size(), "?"))
                                + ")")
                .params(JdbcRows.parameters(args.toArray()))
                .query(Long.class)
                .list();
    }

    public CoreOrderStateView feeBaseline(ProductLine product, long orderId) {
        return jdbc.sql(
                        "SELECT raw_order_state FROM trading_orders WHERE product_line=? AND"
                                + " order_id=?")
                .params(JdbcRows.enumName(product), orderId)
                .query((r, n) -> CoreStateQueryCodec.decodeOrderState(r.getBytes(1)))
                .optional()
                .orElse(null);
    }

    public void persist(ProductLine product, Collection<OrderWrite> writes, long exportSequence) {
        batches.batchUpdate(
                UPSERT,
                writes,
                512,
                (s, write) -> {
                    var o = write.order();
                    s.setString(1, product.name());
                    s.setLong(2, o.orderId());
                    s.setLong(3, o.userId());
                    s.setString(4, o.clientOrderId().isEmpty() ? null : o.clientOrderId());
                    s.setString(5, o.instrumentId());
                    s.setString(6, o.status());
                    s.setLong(7, o.createdAtEpochMillis());
                    s.setLong(8, o.updatedAtEpochMillis());
                    s.setLong(9, o.clusterPosition());
                    s.setLong(10, o.revision());
                    s.setLong(11, exportSequence);
                    s.setBytes(12, write.raw());
                });
    }
}
