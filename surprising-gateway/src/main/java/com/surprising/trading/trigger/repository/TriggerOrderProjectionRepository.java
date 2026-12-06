package com.surprising.trading.trigger.repository;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.CoreTriggerOrderStatus;
import com.surprising.jpa.JpaSqlOperations;
import com.surprising.product.api.ProductLine;
import com.surprising.realtime.api.exception.ReadViewUnavailableException;
import com.surprising.trading.api.utils.*;
import java.time.Instant;
import java.util.*;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Repository;

/** Reads realtime committed trigger facts with their documented initialization association. */
@Repository
public class TriggerOrderProjectionRepository {
    private final JpaSqlOperations jdbc;

    public TriggerOrderProjectionRepository(JpaSqlOperations jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<CoreTriggerOrderStateView> get(
            ProductLine product, Long userId, long triggerId) {
        Guards.rejectIf(
                product == null || triggerId <= 0 || userId != null && userId <= 0,
                "invalid trigger query identity");
        try {
            var args = new ArrayList<Object>(List.of(product.name(), triggerId));
            String user = userId == null ? "" : " AND user_id=?";
            if (userId != null) args.add(userId);
            return readAssociated(
                            product,
                            "SELECT * FROM trading_trigger_orders WHERE product_line=? AND"
                                    + " trigger_order_id=?"
                                    + user,
                            "created_at_epoch_ms DESC,trigger_order_id DESC",
                            this::decode,
                            args.toArray())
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
        var sql = new StringBuilder("SELECT * FROM trading_trigger_orders WHERE product_line=?");
        var args = new ArrayList<Object>();
        args.add(product.name());
        if (userId != null) {
            sql.append(" AND user_id=?");
            args.add(userId);
        }
        if (instrumentId != null) {
            sql.append(" AND instrument_id=?");
            args.add(instrumentId);
        }
        if (status != null) {
            sql.append(" AND status=?");
            args.add(status.name());
        }
        if (triggerId != null) {
            sql.append(" AND trigger_order_id=?");
            args.add(triggerId);
        }
        if (after != null) {
            sql.append(" AND (created_at_epoch_ms,trigger_order_id) ")
                    .append(ascending ? ">" : "<")
                    .append(" (?,?)");
            args.add(after.timestamp().toEpochMilli());
            args.add(after.id());
        }
        String direction = ascending ? " ASC" : " DESC";
        sql.append(" ORDER BY created_at_epoch_ms")
                .append(direction)
                .append(",trigger_order_id")
                .append(direction)
                .append(" LIMIT ?");
        args.add(limit + 1);
        try {
            var values =
                    readAssociated(
                            product,
                            sql.toString(),
                            "created_at_epoch_ms" + direction + ",trigger_order_id" + direction,
                            this::decode,
                            args.toArray());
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

    private <T> List<T> readAssociated(
            ProductLine product,
            String sql,
            String orderBy,
            com.surprising.jpa.JpaSqlOperations.RowMapper<T> mapper,
            Object... values) {
        return jdbc.query(sql + " ORDER BY " + orderBy, mapper, values);
    }
}
