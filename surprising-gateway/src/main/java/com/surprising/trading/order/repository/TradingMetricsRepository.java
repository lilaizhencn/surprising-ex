package com.surprising.trading.order.repository;

import com.surprising.jdbc.JdbcRows;
import com.surprising.product.api.ProductLine;
import com.surprising.realtime.api.exception.ReadViewUnavailableException;
import com.surprising.trading.order.model.OrderDomainModels.StoredTradingMetrics;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只读取trading_stats_snapshots表的原始快照行。 */
@Repository
public class TradingMetricsRepository {
    private final JdbcClient jdbc;

    public TradingMetricsRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<StoredTradingMetrics> find(ProductLine product, int windowMinutes) {
        try {
            return jdbc.sql(
                            "SELECT cluster_position,generated_at_epoch_ms,metrics::text FROM"
                                    + " trading_stats_snapshots WHERE product_line=? AND"
                                    + " window_minutes=?")
                    .params(JdbcRows.enumName(product), windowMinutes)
                    .query(JdbcRows.mapperFor(StoredTradingMetrics.class))
                    .optional();
        } catch (DataAccessException unavailable) {
            throw new ReadViewUnavailableException("TRADING_METRICS_UNAVAILABLE", unavailable);
        }
    }
}
