package com.surprising.price.index.repository;

import com.surprising.jpa.JpaSqlOperations;
import com.surprising.jpa.JpaSqlOperations.BatchSetter;
import com.surprising.price.api.model.PriceApiModels.*;
import com.surprising.trading.api.utils.Guards;
import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Repository;

/** 只负责 {@code price_index_ticks} 表。 */
@Repository
public class IndexPriceTickRepository {
    private static final String INSERT_SQL =
            """
            INSERT INTO price_index_ticks (
                instrument_id, sequence, index_price, status, component_count, valid_component_count,
                total_configured_weight, event_time
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (instrument_id, sequence) DO NOTHING\
            """;
    private static final String DELETE_SQL =
            "DELETE FROM price_index_ticks WHERE instrument_id = ? AND sequence = ?";

    private final JpaSqlOperations jdbcTemplate;

    public IndexPriceTickRepository(JpaSqlOperations jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void saveBatch(List<IndexPriceEvent> events) {
        if (Guards.isEmpty(events)) return;
        jdbcTemplate.batchUpdate(
                INSERT_SQL,
                new BatchSetter() {
                    @Override
                    public void setValues(PreparedStatement ps, int i) throws SQLException {
                        IndexPriceEvent e = events.get(i);
                        ps.setString(1, e.instrumentId());
                        ps.setLong(2, e.sequence());
                        ps.setBigDecimal(3, e.indexPrice());
                        ps.setString(4, e.status().name());
                        ps.setInt(5, e.componentCount());
                        ps.setInt(6, e.validComponentCount());
                        ps.setBigDecimal(7, e.totalConfiguredWeight());
                        ps.setTimestamp(8, Timestamp.from(e.eventTime()));
                    }

                    @Override
                    public int getBatchSize() {
                        return events.size();
                    }
                });
    }

    public List<IndexPriceTick> history(
            String instrumentId, Instant startTime, Instant endTime, int limit) {
        return jdbcTemplate.query(
                """
                SELECT instrument_id, sequence, index_price, status, component_count, valid_component_count, event_time
                  FROM price_index_ticks
                 WHERE instrument_id = ? AND event_time >= ? AND event_time < ? AND index_price IS NOT NULL
                 ORDER BY event_time ASC LIMIT ?\
                """,
                IndexPriceTick.class,
                instrumentId,
                startTime,
                endTime,
                limit);
    }

    public List<TickKey> findExpiredForDeletion(Instant cutoff, int limit) {
        if (limit <= 0) return List.of();
        return jdbcTemplate.query(
                """
                SELECT instrument_id, sequence FROM price_index_ticks
                 WHERE event_time < ? ORDER BY event_time ASC, instrument_id ASC, sequence ASC LIMIT ? FOR UPDATE SKIP LOCKED\
                """,
                TickKey.class,
                cutoff,
                limit);
    }

    public int deleteByKeys(List<TickKey> keys) {
        return deleteByKeys(jdbcTemplate, DELETE_SQL, keys);
    }

    static int deleteByKeys(JpaSqlOperations jdbcTemplate, String sql, List<TickKey> keys) {
        if (Guards.isEmpty(keys)) return 0;
        int[] results =
                jdbcTemplate.batchUpdate(
                        sql,
                        new BatchSetter() {
                            @Override
                            public void setValues(PreparedStatement ps, int i) throws SQLException {
                                TickKey k = keys.get(i);
                                ps.setString(1, k.instrumentId());
                                ps.setLong(2, k.sequence());
                            }

                            @Override
                            public int getBatchSize() {
                                return keys.size();
                            }
                        });
        int affected = 0;
        for (int r : results) affected += r == Statement.SUCCESS_NO_INFO ? 1 : Math.max(0, r);
        return affected;
    }

    public record IndexPriceTick(
            String instrumentId,
            long sequence,
            BigDecimal indexPrice,
            PriceStatus status,
            int componentCount,
            int validComponentCount,
            Instant eventTime) {}

    public record TickKey(String instrumentId, long sequence) {}
}
