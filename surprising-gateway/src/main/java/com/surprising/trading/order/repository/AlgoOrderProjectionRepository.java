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
    private static final String ORDER_BY = "created_at_epoch_ms DESC,algo_order_id DESC";
    private final JdbcClient jdbc;

    public AlgoOrderProjectionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<CoreAlgoOrderView> openOrders(
            ProductLine product, long userId, String instrumentId, int limit) {
        var args = new ArrayList<Object>(List.of(product.name(), userId));
        var sql =
                new StringBuilder(
                        "SELECT * FROM trading_algo_orders WHERE product_line=? AND user_id=? AND"
                                + " status_code IN (0,1,2)");
        if (instrumentId != null) {
            sql.append(" AND instrument_id=?");
            args.add(instrumentId);
        }
        sql.append(" ORDER BY ").append(ORDER_BY).append(" LIMIT ?");
        args.add(limit);
        return query(sql.toString(), args.toArray());
    }

    public CoreAlgoOrderView byId(ProductLine product, long userId, long id) {
        return one(product, userId, "algo_order_id", id);
    }

    public CoreAlgoOrderView byClient(ProductLine product, long userId, String key) {
        return one(product, userId, "client_algo_order_id", key);
    }

    private CoreAlgoOrderView one(
            ProductLine product, long userId, String column, Object identity) {
        var rows =
                query(
                        "SELECT * FROM trading_algo_orders WHERE product_line=? AND user_id=? AND "
                                + column
                                + "=? ORDER BY "
                                + ORDER_BY,
                        product.name(),
                        userId,
                        identity);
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
