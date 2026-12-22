package com.surprising.price.index.repository;

import com.surprising.jdbc.JdbcRows;
import com.surprising.price.api.model.PriceApiModels.*;
import com.surprising.price.index.repository.IndexPriceTickRepository.TickKey;
import com.surprising.trading.api.utils.Guards;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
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

    private final JdbcClient jdbc;
    private final JdbcTemplate batches;

    public IndexPriceComponentRepository(JdbcTemplate batches) {
        this.batches = batches;
        this.jdbc = JdbcClient.create(batches);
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
                            JdbcRows.enumName(c.status()),
                            c.reason(),
                            JdbcRows.timestamp(c.sourceTime()),
                            JdbcRows.timestamp(c.receivedAt()),
                            c.latencyMillis()
                        });
            }
        }
        if (!batch.isEmpty()) batches.batchUpdate(INSERT_SQL, batch);
    }

    public List<IndexComponentSnapshot> find(String instrumentId, long sequence) {
        return jdbc.sql(
                        """
                        SELECT source, source_symbol, price, bid_price, ask_price,
                               configured_weight, effective_weight, status, reason, source_time, received_at, latency_millis
                          FROM price_index_components WHERE instrument_id = ? AND sequence = ? ORDER BY source ASC\
                        """)
                .params(instrumentId, sequence)
                .query((rs, rowNum) ->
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
                                JdbcRows.toInstant(rs, "source_time"),
                                JdbcRows.toInstant(rs, "received_at"),
                                JdbcRows.getNullableLong(rs, "latency_millis"),
                                null))
                .list();
    }

    public int deleteByKeys(List<TickKey> keys) {
        return IndexPriceTickRepository.deleteByKeys(batches, DELETE_SQL, keys);
    }
}
