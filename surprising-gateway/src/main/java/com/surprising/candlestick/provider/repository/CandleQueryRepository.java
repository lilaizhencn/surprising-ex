package com.surprising.candlestick.provider.repository;

import com.surprising.candlestick.api.model.CandlestickApiModels.*;
import com.surprising.jdbc.JdbcRows;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只负责 {@code market_candles} 表的只读查询。 */
@Repository
public class CandleQueryRepository {
    private static final String SELECT_COLUMNS =
            """
            instrument_id, period, open_time, close_time, open_price, high_price, low_price, close_price,
            base_volume, quote_volume, trade_count, first_trade_id, last_trade_id, first_sequence, last_sequence,
            status, updated_at\
            """;
    private static final RowMapper<CandleResponse> ROW_MAPPER =
            JdbcRows.mapperFor(CandleResponse.class);

    private final JdbcClient jdbc;

    public CandleQueryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<CandleResponse> findRange(
            String instrumentId, String period, Instant startTime, Instant endTime, int limit) {
        CandlePeriod candlePeriod = CandlePeriod.fromCode(period);
        if (candlePeriod != CandlePeriod.M1)
            return findRollupRange(instrumentId, candlePeriod, startTime, endTime, limit);
        return jdbc.sql(
                        "SELECT "
                                + SELECT_COLUMNS
                                + " FROM market_candles WHERE instrument_id = ? AND period = ? AND"
                                + " status = 'CLOSED' AND open_time >= ? AND open_time < ? ORDER BY"
                                + " open_time ASC LIMIT ?")
                .params(
                        instrumentId,
                        period,
                        Timestamp.from(startTime),
                        Timestamp.from(endTime),
                        limit)
                .query(ROW_MAPPER)
                .list();
    }

    /** Last completed real minute before a query window; only its close seeds empty periods. */
    public Optional<CandleResponse> findBefore(String instrumentId, Instant before) {
        return jdbc.sql(
                        "SELECT "
                                + SELECT_COLUMNS
                                + " FROM market_candles WHERE instrument_id = ? AND period = '1m'"
                                + " AND status = 'CLOSED' AND close_time <= ? ORDER BY open_time"
                                + " DESC LIMIT 1")
                .params(instrumentId, Timestamp.from(before))
                .query(ROW_MAPPER)
                .optional();
    }

    public Optional<CandleResponse> findLatest(String instrumentId, String period) {
        CandlePeriod candlePeriod = CandlePeriod.fromCode(period);
        if (candlePeriod != CandlePeriod.M1) return findLatestRollup(instrumentId, candlePeriod);
        return jdbc.sql(
                        "SELECT "
                                + SELECT_COLUMNS
                                + " FROM market_candles WHERE instrument_id = ? AND period = ? AND"
                                + " status = 'CLOSED' ORDER BY open_time DESC LIMIT 1")
                .params(instrumentId, period)
                .query(ROW_MAPPER)
                .optional();
    }

    private List<CandleResponse> findRollupRange(
            String instrumentId,
            CandlePeriod period,
            Instant startTime,
            Instant endTime,
            int limit) {
        long bucketSeconds = period.duration().toSeconds();
        Instant inputStart = period.floor(startTime);
        Instant endFloor = period.floor(endTime);
        Instant inputEnd = endFloor.equals(endTime) ? endTime : endFloor.plus(period.duration());
        String sql =
                rollupSql(
                        "AND open_time >= ? AND open_time < ?",
                        "AND open_time >= ? AND open_time < ? ORDER BY open_time ASC LIMIT ?");
        return jdbc.sql(sql)
                .params(
                        bucketSeconds,
                        bucketSeconds,
                        instrumentId,
                        Timestamp.from(inputStart),
                        Timestamp.from(inputEnd),
                        period.code(),
                        bucketSeconds,
                        bucketSeconds,
                        Timestamp.from(startTime),
                        Timestamp.from(endTime),
                        limit)
                .query(ROW_MAPPER)
                .list();
    }

    private Optional<CandleResponse> findLatestRollup(String instrumentId, CandlePeriod period) {
        long bucketSeconds = period.duration().toSeconds();
        return jdbc.sql(rollupSql("", "ORDER BY open_time DESC LIMIT 1"))
                .params(
                        bucketSeconds,
                        bucketSeconds,
                        instrumentId,
                        period.code(),
                        bucketSeconds,
                        bucketSeconds)
                .query(ROW_MAPPER)
                .optional();
    }

    private static String rollupSql(String minuteBounds, String ordering) {
        return """
        WITH bucketed AS (
            SELECT *, to_timestamp(floor(extract(epoch FROM open_time) / ?) * ?) AS bucket_open
              FROM market_candles
             WHERE instrument_id = ? AND period = '1m' AND status = 'CLOSED' %s
        ), rollups AS (
            SELECT instrument_id, ? AS period, bucket_open AS open_time,
                   bucket_open + (? * interval '1 second') AS close_time,
                   (array_agg(open_price ORDER BY open_time ASC))[1] AS open_price,
                   max(high_price) AS high_price, min(low_price) AS low_price,
                   (array_agg(close_price ORDER BY open_time DESC))[1] AS close_price,
                   sum(base_volume) AS base_volume, sum(quote_volume) AS quote_volume, sum(trade_count) AS trade_count,
                   (array_agg(first_trade_id ORDER BY open_time ASC) FILTER (WHERE first_trade_id IS NOT NULL))[1] AS first_trade_id,
                   (array_agg(last_trade_id ORDER BY open_time DESC) FILTER (WHERE last_trade_id IS NOT NULL))[1] AS last_trade_id,
                   (array_agg(first_sequence ORDER BY open_time ASC) FILTER (WHERE first_sequence IS NOT NULL))[1] AS first_sequence,
                   (array_agg(last_sequence ORDER BY open_time DESC) FILTER (WHERE last_sequence IS NOT NULL))[1] AS last_sequence,
                   CASE WHEN bucket_open + (? * interval '1 second') <= CURRENT_TIMESTAMP THEN 'CLOSED' ELSE 'PARTIAL' END AS status,
                   max(updated_at) AS updated_at
              FROM bucketed GROUP BY instrument_id, bucket_open
        )
        SELECT %s FROM rollups WHERE true %s\
        """
                .formatted(minuteBounds, SELECT_COLUMNS, ordering);
    }
}
