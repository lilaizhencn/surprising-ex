package com.surprising.instrument.provider.repository;

import com.surprising.instrument.provider.model.InstrumentProviderModels.InstrumentOutboxRecord;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只负责 {@code instrument_outbox_events} 表。 */
@Repository
public class InstrumentOutboxRepository {
    private final JdbcClient jdbc;

    public InstrumentOutboxRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public long enqueue(
            String aggregateType,
            long aggregateId,
            String topic,
            String eventKey,
            String eventType,
            String payload,
            Instant now) {
        Long id =
                jdbc.sql("SELECT nextval('instrument_outbox_event_seq')")
                        .query(Long.class)
                        .single();
        Guards.rejectStateIf(id == null, "无法分配 instrument outbox 事件编号");
        int rows =
                jdbc.sql(
                                """
                                INSERT INTO instrument_outbox_events (
                                    id, aggregate_type, aggregate_id, topic, event_key, event_type,
                                    payload, next_attempt_at, created_at, updated_at
                                ) VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?)\
                                """)
                        .params(
                                id,
                                aggregateType,
                                aggregateId,
                                topic,
                                eventKey,
                                eventType,
                                payload,
                                JdbcRows.timestamp(now),
                                JdbcRows.timestamp(now),
                                JdbcRows.timestamp(now))
                        .update();
        Guards.rejectStateIf(rows != 1, () -> "instrument outbox 事件写入失败: " + id);
        return id;
    }

    /** 每个 topic/key 只领取最早的一条消息，保证多节点发布时同一交易品种严格有序。 */
    public List<InstrumentOutboxRecord> claimPending(int limit, Instant leaseUntil, Instant now) {
        return jdbc.sql(
                        """
                        WITH heads AS MATERIALIZED (
                            SELECT DISTINCT ON (topic, event_key) id, xmin::text::bigint AS row_version
                              FROM instrument_outbox_events WHERE published_at IS NULL ORDER BY topic, event_key, id
                        ), candidates AS MATERIALIZED (
                            SELECT e.id, h.row_version FROM instrument_outbox_events e JOIN heads h ON h.id = e.id
                             WHERE e.next_attempt_at <= ? ORDER BY e.next_attempt_at, e.id LIMIT ?
                        )
                        UPDATE instrument_outbox_events e SET next_attempt_at = ?, updated_at = ?
                         WHERE (e.id, e.xmin::text::bigint) IN (SELECT id, row_version FROM candidates)
                        RETURNING e.id, e.topic, e.event_key, e.event_type, e.payload::text AS payload, e.next_attempt_at\
                        """)
                .params(
                        JdbcRows.timestamp(now),
                        Math.max(1, limit),
                        JdbcRows.timestamp(leaseUntil),
                        JdbcRows.timestamp(now))
                .query(JdbcRows.mapperFor(InstrumentOutboxRecord.class))
                .list();
    }

    public void markPublished(long id, Instant now) {
        int rows =
                jdbc.sql(
                                "UPDATE instrument_outbox_events SET published_at = ?, updated_at ="
                                    + " ?, last_error = NULL WHERE id = ? AND published_at IS NULL")
                        .params(JdbcRows.timestamp(now), JdbcRows.timestamp(now), id)
                        .update();
        Guards.rejectStateIf(rows != 1, () -> "instrument outbox 发布状态更新失败: " + id);
    }

    public void markFailed(long id, String error, Instant now) {
        String truncated =
                error == null || error.length() <= 1000 ? error : error.substring(0, 1000);
        int rows =
                jdbc.sql(
                                """
                                UPDATE instrument_outbox_events
                                   SET attempts = attempts + 1, last_error = ?,
                                       next_attempt_at = CAST(? AS TIMESTAMPTZ) + (CAST(power(2, LEAST(attempts, 6)) AS INTEGER) * INTERVAL '1 second'),
                                       updated_at = ?
                                 WHERE id = ? AND published_at IS NULL\
                                """)
                        .params(truncated, JdbcRows.timestamp(now), JdbcRows.timestamp(now), id)
                        .update();
        Guards.rejectStateIf(rows != 1, () -> "instrument outbox 失败状态更新失败: " + id);
    }

    public int deletePublishedBefore(Instant cutoff, int limit) {
        return jdbc.sql(
                        """
                        WITH candidates AS (
                            SELECT id FROM instrument_outbox_events WHERE published_at < ? ORDER BY published_at, id LIMIT ? FOR UPDATE SKIP LOCKED
                        )
                        DELETE FROM instrument_outbox_events e USING candidates c WHERE e.id = c.id\
                        """)
                .params(JdbcRows.timestamp(cutoff), Math.max(1, limit))
                .update();
    }
}
