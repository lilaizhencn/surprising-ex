package com.surprising.price.index.repository;

import com.surprising.jpa.JpaSqlOperations;
import com.surprising.jpa.JpaSqlOperations.BatchSetter;
import com.surprising.price.api.model.PriceApiModels.*;
import com.surprising.price.index.repository.IndexPriceTickRepository.TickKey;
import com.surprising.trading.api.utils.Guards;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Repository;

/** 只负责 {@code price_index_components} 表。 */
@Repository
public class IndexPriceComponentRepository {
    private static final String INSERT_SQL =
            """
            INSERT INTO price_index_components (
                instrument_id, sequence, source, source_symbol, price, bid_price, ask_price,
                configured_weight, effective_weight, status, reason, source_time, received_at, latency_millis
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (instrument_id, sequence, source) DO NOTHING\
            """;
    private static final String DELETE_SQL =
            "DELETE FROM price_index_components WHERE instrument_id = ? AND sequence = ?";

    private final JpaSqlOperations jdbcTemplate;

    public IndexPriceComponentRepository(JpaSqlOperations jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void saveBatch(List<IndexPriceEvent> events) {
        if (Guards.isEmpty(events)) return;
        List<Object[]> batch = new ArrayList<>();
        for (IndexPriceEvent event : events) {
            if (event.components() == null) continue;
            for (IndexComponentSnapshot c : event.components()) {
                batch.add(
                        new Object[] {
                            event.instrumentId(),
                            event.sequence(),
                            c.source(),
                            c.sourceSymbol(),
                            c.price(),
                            c.bidPrice(),
                            c.askPrice(),
                            c.configuredWeight(),
                            c.effectiveWeight(),
                            c.status(),
                            c.reason(),
                            c.sourceTime(),
                            c.receivedAt(),
                            c.latencyMillis()
                        });
            }
        }
        if (!batch.isEmpty()) jdbcTemplate.batchUpdate(INSERT_SQL, batch);
    }

    public List<IndexComponentSnapshot> find(String instrumentId, long sequence) {
        return jdbcTemplate.query(
                """
                SELECT source, source_symbol, price, bid_price, ask_price,
                       configured_weight, effective_weight, status, reason, source_time, received_at, latency_millis
                  FROM price_index_components WHERE instrument_id = ? AND sequence = ? ORDER BY source ASC\
                """,
                (rs, rowNum) ->
                        new IndexComponentSnapshot(
                                rs.getString("source"),
                                rs.getString("source_symbol"),
                                rs.getBigDecimal("price"),
                                rs.getBigDecimal("bid_price"),
                                rs.getBigDecimal("ask_price"),
                                rs.getBigDecimal("configured_weight"),
                                rs.getBigDecimal("effective_weight"),
                                SourceStatus.valueOf(rs.getString("status")),
                                rs.getString("reason"),
                                JpaSqlOperations.toInstant(rs, "source_time"),
                                JpaSqlOperations.toInstant(rs, "received_at"),
                                JpaSqlOperations.getNullableLong(rs, "latency_millis"),
                                null),
                instrumentId,
                sequence);
    }

    public int deleteByKeys(List<TickKey> keys) {
        if (Guards.isEmpty(keys)) return 0;
        int[] results =
                jdbcTemplate.batchUpdate(
                        DELETE_SQL,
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
}
