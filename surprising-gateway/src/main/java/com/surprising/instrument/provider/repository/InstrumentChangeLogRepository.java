package com.surprising.instrument.provider.repository;

import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.jdbc.JdbcRows;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Append-only operational evidence, never a source of executable historical configurations. */
@Repository
public class InstrumentChangeLogRepository {
    private final JdbcClient jdbc;

    public InstrumentChangeLogRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public long nextId() {
        return jdbc.sql("SELECT nextval('instrument_change_log_sequence')")
                .query(Long.class)
                .single();
    }

    public void append(
            ProductLine line,
            int instrumentId,
            String symbol,
            long id,
            String operator,
            String reason,
            Instant now,
            String before,
            String after) {
        Guards.rejectIf(
                Guards.isBlank(operator) || Guards.isBlank(reason),
                "instrument change operator and reason are required");
        jdbc.sql(
                        """
                        INSERT INTO instrument_change_log(product_line,instrument_id,symbol,change_id,operator_id,reason,changed_at,before_values,after_values)
                        VALUES(?,?,?,?,?,?,?,?::jsonb,?::jsonb)\
                        """)
                .params(
                        line.name(),
                        instrumentId,
                        symbol,
                        id,
                        operator,
                        reason,
                        Timestamp.from(now),
                        before,
                        after)
                .update();
    }

    public InstrumentTradeEncoding tradeEncoding(ProductLine line, int instrumentId, long id) {
        Guards.rejectIf(
                line == null || instrumentId <= 0 || id <= 0, "invalid trade audit reference");
        return jdbc.sql(
                        """
                        SELECT (l.after_values->>'priceTickUnits')::bigint, (l.after_values->>'quantityStepUnits')::bigint,
                               (l.after_values->>'baseScaleUnits')::bigint, (l.after_values->>'quoteScaleUnits')::bigint
                          FROM instrument_change_log l WHERE l.product_line=? AND l.instrument_id=? AND l.change_id=?\
                        """)
                .params(JdbcRows.enumName(line), instrumentId, id)
                .query(JdbcRows.mapperFor(InstrumentTradeEncoding.class))
                .single();
    }

    public List<InstrumentChangeEntry> list(
            ProductLine line, int instrumentId, long beforeId, int limit) {
        Guards.rejectIf(
                line == null || instrumentId <= 0 || beforeId < 0 || limit < 1 || limit > 100,
                "invalid audit query");
        return jdbc.sql(
                        """
                        SELECT change_id,operator_id,reason,changed_at,before_values::text,after_values::text
                          FROM instrument_change_log WHERE product_line=? AND instrument_id=? AND (?=0 OR change_id<?)
                         ORDER BY change_id DESC LIMIT ?\
                        """)
                .params(JdbcRows.enumName(line), instrumentId, beforeId, beforeId, limit)
                .query(JdbcRows.mapperFor(InstrumentChangeEntry.class))
                .list();
    }
}
