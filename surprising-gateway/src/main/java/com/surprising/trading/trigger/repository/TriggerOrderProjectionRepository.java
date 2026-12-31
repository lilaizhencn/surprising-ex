package com.surprising.trading.trigger.repository;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.CoreTriggerOrderStatus;
import com.surprising.jdbc.JdbcRows;
import com.surprising.product.api.ProductLine;
import com.surprising.realtime.api.exception.ReadViewUnavailableException;
import com.surprising.trading.api.utils.*;
import java.time.Instant;
import java.util.*;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Reads realtime committed trigger facts with their documented initialization association. */
@Repository
public class TriggerOrderProjectionRepository {
    private static final String GET_SQL =
            """
            SELECT * FROM trading_trigger_orders
            WHERE product_line = ?
              AND trigger_order_id = ?
              AND (CAST(? AS bigint) IS NULL OR user_id = ?)
            ORDER BY created_at_epoch_ms DESC, trigger_order_id DESC
            """;
    private static final String SEARCH_DESC_SQL =
            """
            SELECT * FROM trading_trigger_orders
            WHERE product_line = ?
              AND (CAST(? AS bigint) IS NULL OR user_id = ?)
              AND (CAST(? AS text) IS NULL OR instrument_id = ?)
              AND (CAST(? AS text) IS NULL OR status = ?)
              AND (CAST(? AS bigint) IS NULL OR trigger_order_id = ?)
              AND (
                CAST(? AS bigint) IS NULL
                OR (created_at_epoch_ms, trigger_order_id) < (CAST(? AS bigint), CAST(? AS bigint))
              )
            ORDER BY created_at_epoch_ms DESC, trigger_order_id DESC
            LIMIT ?
            """;
    private static final String SEARCH_ASC_SQL =
            """
            SELECT * FROM trading_trigger_orders
            WHERE product_line = ?
              AND (CAST(? AS bigint) IS NULL OR user_id = ?)
              AND (CAST(? AS text) IS NULL OR instrument_id = ?)
              AND (CAST(? AS text) IS NULL OR status = ?)
              AND (CAST(? AS bigint) IS NULL OR trigger_order_id = ?)
              AND (
                CAST(? AS bigint) IS NULL
                OR (created_at_epoch_ms, trigger_order_id) > (CAST(? AS bigint), CAST(? AS bigint))
              )
            ORDER BY created_at_epoch_ms ASC, trigger_order_id ASC
            LIMIT ?
            """;
    private final JdbcClient jdbc;

    public TriggerOrderProjectionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<CoreTriggerOrderStateView> get(
            ProductLine product, Long userId, long triggerId) {
        Guards.rejectIf(
                product == null || triggerId <= 0 || userId != null && userId <= 0,
                "invalid trigger query identity");
        try {
            return readAssociated(GET_SQL, this::decode, product.name(), triggerId, userId, userId)
                    .stream()
                    .findFirst();
        } catch (DataAccessException unavailable) {
            throw unavailable(unavailable);
        }
    }

    public record Page(
            List<CoreTriggerOrderStateView> orders,
            String nextCursor,
            boolean hasMore,
            String sort) {}

    public Page search(
            ProductLine product,
            Long userId,
            String instrumentId,
            CoreTriggerOrderStatus status,
            Long triggerId,
            int limit,
            AdminCursorPage.Cursor after,
            boolean ascending) {
        String ordering = ascending ? "createdAt.asc" : "createdAt.desc";
        String statusName = status == null ? null : status.name();
        Long cursorTime = after == null ? null : after.timestamp().toEpochMilli();
        Long cursorId = after == null ? null : after.id();
        try {
            var values =
                    readAssociated(
                            ascending ? SEARCH_ASC_SQL : SEARCH_DESC_SQL,
                            this::decode,
                            product.name(),
                            userId,
                            userId,
                            instrumentId,
                            instrumentId,
                            statusName,
                            statusName,
                            triggerId,
                            triggerId,
                            cursorTime,
                            cursorTime,
                            cursorId,
                            limit + 1);
            boolean more = values.size() > limit;
            var page = List.copyOf(more ? values.subList(0, limit) : values);
            var last = page.isEmpty() ? null : page.getLast();
            String next =
                    !more
                            ? null
                            : AdminCursorPage.encodeCursor(
                                    Instant.ofEpochMilli(last.createdAtEpochMillis()),
                                    last.triggerOrderId());
            return new Page(page, next, more, ordering);
        } catch (DataAccessException unavailable) {
            throw unavailable(unavailable);
        }
    }

    private CoreTriggerOrderStateView decode(java.sql.ResultSet rs, int row)
            throws java.sql.SQLException {
        try {
            var values = CoreTriggerOrderCodec.decodeList(rs.getBytes("raw_trigger_state"));
            Guards.rejectStateIf(values.size() != 1, "invalid trigger row size");
            var v = values.getFirst();
            if (!v.productLine().name().equals(rs.getString("product_line"))
                    || v.triggerOrderId() != rs.getLong("trigger_order_id")
                    || v.userId() != rs.getLong("user_id")
                    || !v.instrumentId().equals(rs.getString("instrument_id"))
                    || !v.clientTriggerOrderId().equals(rs.getString("client_trigger_order_id"))
                    || !v.status().name().equals(rs.getString("status"))
                    || v.revision() != rs.getLong("revision")
                    || v.createdAtEpochMillis() != rs.getLong("created_at_epoch_ms")
                    || v.updatedAtEpochMillis() != rs.getLong("updated_at_epoch_ms"))
                throw new IllegalStateException("trigger row identity mismatch");
            return v;
        } catch (RuntimeException invalid) {
            throw new ReadViewUnavailableException("TRIGGER_READ_VIEW_INVALID", invalid);
        }
    }

    private static ReadViewUnavailableException unavailable(Exception cause) {
        return new ReadViewUnavailableException("TRIGGER_READ_VIEW_UNAVAILABLE", cause);
    }

    private <T> List<T> readAssociated(String sql, RowMapper<T> mapper, Object... values) {
        return jdbc.sql(sql)
                .params(JdbcRows.parameters(values))
                .query(mapper)
                .list();
    }
}
