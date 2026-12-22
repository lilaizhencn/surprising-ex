package com.surprising.price.mark.repository;

import com.surprising.jdbc.JdbcRows;
import com.surprising.price.api.model.PriceApiModels.*;
import com.surprising.price.mark.model.MarkPriceModels.MarkPriceAuditRecord;
import com.surprising.trading.api.utils.Guards;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只负责 {@code price_mark_ticks} 表。 */
@Repository
public class MarkPriceTickRepository {
    private static final String INSERT_SQL =
            """
            INSERT INTO price_mark_ticks (
                product_line, instrument_id, instrument_change_id, sequence, mark_price, mark_price_units,
                mark_price_ticks, index_price, price1, price2, last_trade_price,
                best_bid_price, best_ask_price, funding_rate, next_funding_time, time_until_funding_seconds,
                basis_average, basis_window_seconds, clamp_low, clamp_high, status, event_time, published_at,
                calculation_inputs
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
            ON CONFLICT DO NOTHING\
            """;

    private final JdbcClient jdbc;
    private final JdbcTemplate batches;

    public MarkPriceTickRepository(JdbcTemplate batches) {
        this.batches = batches;
        this.jdbc = JdbcClient.create(batches);
    }

    public void saveBatch(List<MarkPriceAuditRecord> records) {
        if (Guards.isEmpty(records)) return;
        batches.batchUpdate(
                INSERT_SQL,
                new BatchPreparedStatementSetter() {
                    @Override
                    public void setValues(PreparedStatement ps, int i) throws SQLException {
                        MarkPriceAuditRecord r = records.get(i);
                        MarkPriceEvent e = r.event().result();
                        ps.setString(1, e.productLine().name());
                        ps.setString(2, e.instrumentId());
                        ps.setLong(3, e.instrumentChangeId());
                        ps.setLong(4, e.sequence());
                        ps.setBigDecimal(5, e.markPrice());
                        ps.setLong(6, e.markPriceUnits());
                        ps.setLong(7, e.markPriceTicks());
                        ps.setBigDecimal(8, e.indexPrice());
                        ps.setBigDecimal(9, e.price1());
                        ps.setBigDecimal(10, e.price2());
                        ps.setBigDecimal(11, e.lastTradePrice());
                        ps.setBigDecimal(12, e.bestBidPrice());
                        ps.setBigDecimal(13, e.bestAskPrice());
                        ps.setBigDecimal(14, e.fundingRate());
                        ps.setTimestamp(
                                15,
                                e.nextFundingTime() == null
                                        ? null
                                        : Timestamp.from(e.nextFundingTime()));
                        ps.setLong(16, e.timeUntilFundingSeconds());
                        ps.setBigDecimal(17, e.basisAverage());
                        ps.setLong(18, e.basisWindowSeconds());
                        ps.setBigDecimal(19, e.clampLow());
                        ps.setBigDecimal(20, e.clampHigh());
                        ps.setString(21, e.status().name());
                        ps.setTimestamp(22, Timestamp.from(e.eventTime()));
                        ps.setTimestamp(23, Timestamp.from(e.publishedAt()));
                        ps.setString(24, r.payloadJson());
                    }

                    @Override
                    public int getBatchSize() {
                        return records.size();
                    }
                });
    }

    public int deleteBefore(Instant cutoff, int batchSize) {
        return jdbc.sql(
                        "DELETE FROM price_mark_ticks WHERE ctid IN (SELECT ctid FROM"
                                + " price_mark_ticks WHERE event_time < ? LIMIT ?)")
                .params(Timestamp.from(cutoff), batchSize)
                .update();
    }

    public List<MarkPriceResponse> history(
            String instrumentId, Instant startTime, Instant endTime, int limit) {
        return jdbc.sql(
                        "SELECT * FROM price_mark_ticks WHERE instrument_id = ? AND event_time >= ?"
                                + " AND event_time < ? ORDER BY event_time ASC LIMIT ?")
                .params(
                        instrumentId,
                        JdbcRows.timestamp(startTime),
                        JdbcRows.timestamp(endTime),
                        limit)
                .query(JdbcRows.mapperFor(MarkPriceResponse.class))
                .list();
    }
}
