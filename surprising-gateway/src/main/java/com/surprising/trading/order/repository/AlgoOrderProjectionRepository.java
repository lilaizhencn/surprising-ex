package com.surprising.trading.order.repository;

import com.surprising.aeron.protocol.CoreAlgoOrderCodec;
import com.surprising.aeron.protocol.CoreProtocolModels.CoreAlgoOrderView;
import com.surprising.jdbc.JdbcRows;
import com.surprising.product.api.ProductLine;
import com.surprising.realtime.api.exception.ReadViewUnavailableException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** User algo reads use only the latest state produced by realtime committed Archive replay. */
@Repository
public class AlgoOrderProjectionRepository {
    private static final String OPEN_ORDERS_SQL =
            """
            SELECT * FROM trading_algo_orders
            WHERE product_line = ?
              AND user_id = ?
              AND status_code IN (0, 1, 2)
              AND (CAST(? AS text) IS NULL OR instrument_id = ?)
            ORDER BY created_at_epoch_ms DESC, algo_order_id DESC
            LIMIT ?
            """;
    private static final String BY_ID_SQL =
            """
            SELECT * FROM trading_algo_orders
            WHERE product_line = ?
              AND user_id = ?
              AND algo_order_id = ?
            ORDER BY created_at_epoch_ms DESC, algo_order_id DESC
            """;
    private static final String BY_CLIENT_SQL =
            """
            SELECT * FROM trading_algo_orders
            WHERE product_line = ?
              AND user_id = ?
              AND client_algo_order_id = ?
            ORDER BY created_at_epoch_ms DESC, algo_order_id DESC
            """;
    private final JdbcClient jdbc;

    public AlgoOrderProjectionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<CoreAlgoOrderView> openOrders(
            ProductLine product, long userId, String instrumentId, int limit) {
        return query(OPEN_ORDERS_SQL, product.name(), userId, instrumentId, instrumentId, limit);
    }

    public CoreAlgoOrderView byId(ProductLine product, long userId, long id) {
        var rows = query(BY_ID_SQL, product.name(), userId, id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public CoreAlgoOrderView byClient(ProductLine product, long userId, String key) {
        var rows = query(BY_CLIENT_SQL, product.name(), userId, key);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private List<CoreAlgoOrderView> query(String sql, Object... values) {
        try {
            return jdbc.sql(sql)
                    .params(JdbcRows.parameters(values))
                    .query(this::decode)
                    .list();
        } catch (DataAccessException unavailable) {
            throw new ReadViewUnavailableException("ALGO_READ_VIEW_UNAVAILABLE", unavailable);
        }
    }

    private CoreAlgoOrderView decode(ResultSet rs, int row) throws SQLException {
        try {
            var v = CoreAlgoOrderCodec.decode(rs.getBytes("raw_algo_state"));
            if (v.algoOrderId() != rs.getLong("algo_order_id")
                    || v.userId() != rs.getLong("user_id")
                    || !v.instrumentId().equals(rs.getString("instrument_id"))
                    || !v.clientAlgoOrderId().equals(rs.getString("client_algo_order_id"))
                    || v.statusCode() != rs.getInt("status_code")
                    || v.revision() != rs.getLong("revision")
                    || v.createdAtEpochMillis() != rs.getLong("created_at_epoch_ms")
                    || v.updatedAtEpochMillis() != rs.getLong("updated_at_epoch_ms")
                    || v.executedQuantitySteps() < 0
                    || v.activeQuantitySteps() < 0
                    || Math.addExact(v.executedQuantitySteps(), v.activeQuantitySteps())
                            > v.quantitySteps())
                throw new IllegalStateException("algo read view identity or progress mismatch");
            return v;
        } catch (RuntimeException invalid) {
            throw new ReadViewUnavailableException("ALGO_READ_VIEW_INVALID", invalid);
        }
    }
}
