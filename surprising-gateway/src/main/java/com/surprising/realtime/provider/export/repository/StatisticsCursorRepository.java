package com.surprising.realtime.provider.export.repository;

import com.surprising.jdbc.JdbcRows;
import com.surprising.product.api.ProductLine;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 仅访问trading_stats_cursors；Service在相同事务中合并分钟计数并推进提交前缀。 */
@Repository
@ConditionalOnProperty(
        prefix = "surprising.trade-export",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class StatisticsCursorRepository {
    private final JdbcClient jdbc;

    public StatisticsCursorRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public long lock(ProductLine product) {
        jdbc.sql("INSERT INTO trading_stats_cursors VALUES (?,0) ON CONFLICT DO NOTHING")
                .params(JdbcRows.enumName(product))
                .update();
        return jdbc.sql(
                        "SELECT last_command_position FROM trading_stats_cursors WHERE"
                                + " product_line=? FOR UPDATE")
                .params(JdbcRows.enumName(product))
                .query(Long.class)
                .single();
    }

    public List<Long> current(ProductLine product) {
        return jdbc.sql(
                        "SELECT last_command_position FROM trading_stats_cursors WHERE"
                                + " product_line=?")
                .params(JdbcRows.enumName(product))
                .query(Long.class)
                .list();
    }

    public void advance(ProductLine product, long position) {
        jdbc.sql("UPDATE trading_stats_cursors SET last_command_position=? WHERE product_line=?")
                .params(position, JdbcRows.enumName(product))
                .update();
    }
}
