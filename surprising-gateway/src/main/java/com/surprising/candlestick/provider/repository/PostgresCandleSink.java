package com.surprising.candlestick.provider.repository;

import com.surprising.candlestick.api.model.CandlestickApiModels.*;
import com.surprising.candlestick.provider.model.CandleSnapshot;
import com.surprising.trading.api.utils.Guards;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.List;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 只负责 {@code market_candles} 表的批量写入。
 *
 * <p>只写关闭的分钟快照；迟到成交产生更高版本的完整替换，重复或旧版本不回退历史。
 */
@Repository
public class PostgresCandleSink {
    private static final String UPSERT_SQL =
            """
            INSERT INTO market_candles (
                instrument_id, period, open_time, close_time, open_price, high_price, low_price, close_price,
                base_volume, quote_volume, trade_count, first_trade_id, last_trade_id, first_sequence, last_sequence,
                status, updated_at, source_partition, source_offset
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (instrument_id, period, open_time) DO UPDATE SET
              open_price=EXCLUDED.open_price, high_price=EXCLUDED.high_price, low_price=EXCLUDED.low_price,
              close_price=EXCLUDED.close_price, base_volume=EXCLUDED.base_volume, quote_volume=EXCLUDED.quote_volume,
              trade_count=EXCLUDED.trade_count, first_trade_id=EXCLUDED.first_trade_id, last_trade_id=EXCLUDED.last_trade_id,
              first_sequence=EXCLUDED.first_sequence, last_sequence=EXCLUDED.last_sequence, status=EXCLUDED.status,
              updated_at=EXCLUDED.updated_at, source_partition=EXCLUDED.source_partition, source_offset=EXCLUDED.source_offset
            WHERE EXCLUDED.trade_count > market_candles.trade_count\
            """;

    private final JdbcTemplate batches;

    public PostgresCandleSink(JdbcTemplate batches) {
        this.batches = batches;
    }

    /** 使用 JDBC batch 持久化完整分钟快照；旧版本和重复重试不覆盖较新成交。 */
    public void upsertBatch(List<CandleSnapshot> candles) {
        if (Guards.isEmpty(candles)) return;
        List<CandleSnapshot> closed =
                candles.stream()
                        .filter(c ->
                                c != null
                                        && c.getStatus() == CandleStatus.CLOSED
                                        && CandlePeriod.M1.code().equals(c.getPeriod()))
                        .toList();
        if (closed.isEmpty()) return;
        batches.batchUpdate(
                UPSERT_SQL,
                new BatchPreparedStatementSetter() {
                    @Override
                    public void setValues(PreparedStatement ps, int i) throws SQLException {
                        CandleSnapshot c = closed.get(i);
                        ps.setString(1, c.getInstrumentId());
                        ps.setString(2, c.getPeriod());
                        ps.setTimestamp(3, Timestamp.from(c.getOpenTime()));
                        ps.setTimestamp(4, Timestamp.from(c.getCloseTime()));
                        ps.setBigDecimal(5, c.getOpenPrice());
                        ps.setBigDecimal(6, c.getHighPrice());
                        ps.setBigDecimal(7, c.getLowPrice());
                        ps.setBigDecimal(8, c.getClosePrice());
                        ps.setBigDecimal(9, c.getBaseVolume());
                        ps.setBigDecimal(10, c.getQuoteVolume());
                        ps.setLong(11, c.getTradeCount());
                        ps.setString(12, c.getFirstTradeId());
                        ps.setString(13, c.getLastTradeId());
                        if (c.getFirstSequence() == null) ps.setNull(14, Types.BIGINT);
                        else ps.setLong(14, c.getFirstSequence());
                        if (c.getLastSequence() == null) ps.setNull(15, Types.BIGINT);
                        else ps.setLong(15, c.getLastSequence());
                        ps.setString(16, c.getStatus().name());
                        ps.setTimestamp(17, Timestamp.from(c.getUpdatedAt()));
                        if (c.getSourcePartition() == null) ps.setNull(18, Types.INTEGER);
                        else ps.setInt(18, c.getSourcePartition());
                        if (c.getSourceOffset() == null) ps.setNull(19, Types.BIGINT);
                        else ps.setLong(19, c.getSourceOffset());
                    }

                    @Override
                    public int getBatchSize() {
                        return closed.size();
                    }
                });
    }
}
