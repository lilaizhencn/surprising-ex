package com.surprising.realtime.provider.export.repository;

import com.surprising.jdbc.JdbcRows;
import com.surprising.product.api.ProductLine;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

/** 仅访问trading_stats_snapshots；同一事务发布四窗口的同一提交前缀。 */
@Repository
@ConditionalOnProperty(
        prefix = "surprising.trade-export",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class StatisticsSnapshotRepository {
    private final JdbcClient jdbc;
    private final ObjectMapper json = new ObjectMapper();

    public StatisticsSnapshotRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void publish(
            ProductLine product, int window, long position, long now, Map<String, Object> data) {
        jdbc.sql(
                        """
                        INSERT INTO trading_stats_snapshots VALUES (?,?,?,?,?::jsonb)
                        ON CONFLICT (product_line,window_minutes) DO UPDATE SET cluster_position=EXCLUDED.cluster_position,
                          generated_at_epoch_ms=EXCLUDED.generated_at_epoch_ms,metrics=EXCLUDED.metrics
                        WHERE trading_stats_snapshots.cluster_position<=EXCLUDED.cluster_position\
                        """)
                .params(
                        JdbcRows.enumName(product),
                        window,
                        position,
                        now,
                        json.writeValueAsString(data))
                .update();
    }
}
