package com.surprising.instrument.provider.repository;

import com.surprising.instrument.provider.model.MarketSummaryRows.Sample;
import com.surprising.jdbc.JdbcRows;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 必要关联只读例外：market_candles提供已关闭1m样本；instruments仅认证instrumentId唯一产品归属。 */
@Repository
public class MarketSummaryRepository {
    private final JdbcClient jdbc;

    public MarketSummaryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<Sample> samples(List<Integer> instrumentIds, Instant since, Instant until) {
        if (instrumentIds.isEmpty()) return List.of();
        Map<String, Object> args =
                Map.of(
                        "ids",
                        instrumentIds.stream().map(String::valueOf).toList(),
                        "since",
                        JdbcRows.timestamp(since),
                        "until",
                        JdbcRows.timestamp(until));
        return jdbc.sql(
                        """
                        WITH eligible AS (
                            SELECT i.instrument_id::text AS instrument_id FROM instruments i WHERE i.instrument_id::text IN (:ids)
                             GROUP BY i.instrument_id HAVING count(DISTINCT i.product_line) = 1
                        ), samples AS (
                            SELECT e.instrument_id, p.close_price AS open_price, p.close_price AS high_price, p.close_price AS low_price,
                                   p.close_price, 0::numeric AS base_volume, 0::numeric AS quote_volume, :since::timestamptz AS sample_time, 0 AS sample_order
                              FROM eligible e CROSS JOIN LATERAL (
                                  SELECT c.close_price FROM market_candles c WHERE c.instrument_id = e.instrument_id AND c.period = '1m'
                                     AND c.status = 'CLOSED' AND c.close_time <= :since ORDER BY c.open_time DESC LIMIT 1) p
                            UNION ALL
                            SELECT c.instrument_id, c.open_price, c.high_price, c.low_price, c.close_price, c.base_volume, c.quote_volume, c.open_time, 1
                              FROM market_candles c JOIN eligible e USING (instrument_id)
                             WHERE c.period = '1m' AND c.status = 'CLOSED' AND c.open_time >= :since AND c.open_time < :until
                        )
                        SELECT instrument_id, open_price, high_price, low_price, close_price, base_volume, quote_volume
                          FROM samples ORDER BY instrument_id, sample_time, sample_order\
                        """)
                .params(args)
                .query((rs, i) ->
                        new Sample(
                                Integer.parseInt(rs.getString("instrument_id")),
                                rs.getBigDecimal("open_price"),
                                rs.getBigDecimal("high_price"),
                                rs.getBigDecimal("low_price"),
                                rs.getBigDecimal("close_price"),
                                rs.getBigDecimal("base_volume"),
                                rs.getBigDecimal("quote_volume")))
                .list();
    }
}
