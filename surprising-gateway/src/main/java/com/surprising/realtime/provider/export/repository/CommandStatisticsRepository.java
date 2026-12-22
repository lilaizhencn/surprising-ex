package com.surprising.realtime.provider.export.repository;

import com.surprising.jdbc.JdbcRows;
import com.surprising.product.api.ProductLine;
import com.surprising.realtime.provider.export.model.CommandStatisticsBucket;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 仅访问trading_command_stats；分钟桶累计、窗口计数及保留期清理。 */
@Repository
@ConditionalOnProperty(
        prefix = "surprising.trade-export",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class CommandStatisticsRepository {
    private final JdbcClient jdbc;
    private final JdbcTemplate batches;

    public CommandStatisticsRepository(JdbcTemplate batches) {
        this.batches = batches;
        this.jdbc = JdbcClient.create(batches);
    }

    public void add(ProductLine product, Map<CommandStatisticsBucket, Long> buckets) {
        batches.batchUpdate(
                """
                INSERT INTO trading_command_stats VALUES (?,?,?,?,?,?,?)
                ON CONFLICT (product_line,minute_epoch_ms,user_id,command_type,command_status,result_code)
                DO UPDATE SET commands=trading_command_stats.commands+EXCLUDED.commands\
                """,
                buckets.entrySet(),
                256,
                (s, e) -> {
                    var k = e.getKey();
                    s.setString(1, product.name());
                    s.setLong(2, k.minute());
                    s.setLong(3, k.user());
                    s.setString(4, k.type().name());
                    s.setString(5, k.status().name());
                    s.setString(6, k.code().name());
                    s.setLong(7, e.getValue());
                });
    }

    public List<Map<String, Object>> breakdown(ProductLine product, long from) {
        return jdbc.sql(
                        "SELECT command_type AS \"commandType\",command_status AS"
                            + " \"status\",result_code AS \"resultCode\",sum(commands) AS"
                            + " \"commands\" FROM trading_command_stats WHERE product_line=? AND"
                            + " minute_epoch_ms>=? GROUP BY command_type,command_status,result_code"
                            + " ORDER BY command_type,command_status,result_code")
                .params(JdbcRows.enumName(product), from)
                .query()
                .listOfRows();
    }

    public long commandUsers(ProductLine product, long from) {
        return jdbc.sql(
                        "SELECT count(DISTINCT user_id) FROM trading_command_stats WHERE"
                                + " product_line=? AND minute_epoch_ms>=?")
                .params(JdbcRows.enumName(product), from)
                .query(Long.class)
                .single();
    }

    public long orderUsers(ProductLine product, long from) {
        return jdbc.sql(
                        "SELECT count(DISTINCT user_id) FROM trading_command_stats WHERE"
                                + " product_line=? AND minute_epoch_ms>=? AND command_type IN"
                                + " ('PLACE_ORDER','PLACE_ORDER_BATCH')")
                .params(JdbcRows.enumName(product), from)
                .query(Long.class)
                .single();
    }

    public void prune(ProductLine product, long before) {
        jdbc.sql("DELETE FROM trading_command_stats WHERE product_line=? AND minute_epoch_ms<?")
                .params(JdbcRows.enumName(product), before)
                .update();
    }
}
