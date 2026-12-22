package com.surprising.instrument.provider.repository;

import com.surprising.instrument.api.model.InstrumentApiModels.InstrumentLifecycleDrainEvent;
import com.surprising.jdbc.JdbcRows;
import com.surprising.product.api.ProductLine;
import com.surprising.product.api.utils.InstrumentIds;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只负责 {@code instrument_lifecycle_drain_acks} 表。 */
@Repository
public class InstrumentLifecycleDrainRepository {
    private final JdbcClient jdbc;

    public InstrumentLifecycleDrainRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void acknowledge(InstrumentLifecycleDrainEvent event, Instant now) {
        int rows =
                jdbc.sql(
                                """
                                INSERT INTO instrument_lifecycle_drain_acks (instrument_id, instrument_change_id, product_line, component, ready_at, updated_at)
                                VALUES (?, ?, ?, ?, ?, ?)
                                ON CONFLICT (product_line, instrument_id, instrument_change_id, component) DO UPDATE SET
                                    product_line = EXCLUDED.product_line,
                                    ready_at = GREATEST(instrument_lifecycle_drain_acks.ready_at, EXCLUDED.ready_at),
                                    updated_at = EXCLUDED.updated_at\
                                """)
                        .params(
                                InstrumentIds.parse(event.instrumentId()),
                                event.instrumentChangeId(),
                                JdbcRows.enumName(event.productLine()),
                                JdbcRows.enumName(event.component()),
                                JdbcRows.timestamp(event.readyAt()),
                                JdbcRows.timestamp(now))
                        .update();
        Guards.rejectStateIf(
                rows != 1, () -> "生命周期清理确认写入失败: " + event.instrumentId() + ":" + event.component());
    }

    public boolean isReady(ProductLine productLine, String instrumentId, long instrumentChangeId) {
        Integer count =
                jdbc.sql(
                                "SELECT COUNT(DISTINCT component)::int FROM"
                                    + " instrument_lifecycle_drain_acks WHERE product_line = ? AND"
                                    + " instrument_id = ? AND instrument_change_id = ? AND"
                                    + " component = 'ORDER'")
                        .params(
                                JdbcRows.enumName(productLine),
                                InstrumentIds.parse(instrumentId),
                                instrumentChangeId)
                        .query(Integer.class)
                        .single();
        return count != null && count == 1;
    }
}
