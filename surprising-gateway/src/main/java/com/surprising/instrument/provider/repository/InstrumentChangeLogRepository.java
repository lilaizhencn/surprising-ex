package com.surprising.instrument.provider.repository;

import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.jpa.JpaSqlOperations;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Repository;

/** Append-only operational evidence, never a source of executable historical configurations. */
@Repository
public class InstrumentChangeLogRepository {
    private final JpaSqlOperations jdbc;

    public InstrumentChangeLogRepository(JpaSqlOperations jdbc) {
        this.jdbc = jdbc;
    }

    public long nextId() {
        return jdbc.queryForObject("SELECT nextval('instrument_change_log_sequence')", Long.class);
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
        jdbc.update(
                """
                INSERT INTO instrument_change_log(product_line,instrument_id,symbol,change_id,operator_id,reason,changed_at,before_values,after_values)
                VALUES(?,?,?,?,?,?,?,?::jsonb,?::jsonb)\
                """,
                line.name(),
                instrumentId,
                symbol,
                id,
                operator,
                reason,
                Timestamp.from(now),
                before,
                after);
    }

    public InstrumentTradeEncoding tradeEncoding(ProductLine line, int instrumentId, long id) {
        Guards.rejectIf(
                line == null || instrumentId <= 0 || id <= 0, "invalid trade audit reference");
        return jdbc.queryForObject(
                """
                SELECT (l.after_values->>'priceTickUnits')::bigint, (l.after_values->>'quantityStepUnits')::bigint,
                       (l.after_values->>'baseScaleUnits')::bigint, (l.after_values->>'quoteScaleUnits')::bigint
                  FROM instrument_change_log l WHERE l.product_line=? AND l.instrument_id=? AND l.change_id=?\
                """,
                InstrumentTradeEncoding.class,
                line,
                instrumentId,
                id);
    }

    public List<InstrumentChangeEntry> list(
            ProductLine line, int instrumentId, long beforeId, int limit) {
        Guards.rejectIf(
                line == null || instrumentId <= 0 || beforeId < 0 || limit < 1 || limit > 100,
                "invalid audit query");
        return jdbc.query(
                """
                SELECT change_id,operator_id,reason,changed_at,before_values::text,after_values::text
                  FROM instrument_change_log WHERE product_line=? AND instrument_id=? AND (?=0 OR change_id<?)
                 ORDER BY change_id DESC LIMIT ?\
                """,
                InstrumentChangeEntry.class,
                line,
                instrumentId,
                beforeId,
                beforeId,
                limit);
    }
}
