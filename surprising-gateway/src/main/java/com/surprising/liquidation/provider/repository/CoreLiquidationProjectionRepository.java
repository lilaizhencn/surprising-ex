package com.surprising.liquidation.provider.repository;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.jdbc.JdbcRows;
import com.surprising.liquidation.provider.model.CoreLiquidationProjection;
import com.surprising.realtime.api.exception.ReadViewUnavailableException;
import com.surprising.trading.api.utils.Guards;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class CoreLiquidationProjectionRepository {
    private static final String SELECT_SQL =
            "SELECT liquidation_id, user_id, instrument_id, asset, margin_mode, position_side,"
                + " signed_quantity_steps, close_quantity_steps, execution_price_ticks,"
                + " liquidation_fee_rate_ppm, liquidation_fee_units, status, updated_at_epoch_ms"
                + " FROM trading_liquidations WHERE product_line = ?";
    private static final RowMapper<CoreLiquidationProjection> ROW_MAPPER =
            (rs, n) ->
                    new CoreLiquidationProjection(
                            rs.getLong("liquidation_id"),
                            rs.getLong("user_id"),
                            rs.getString("instrument_id"),
                            rs.getString("asset"),
                            CoreMarginMode.valueOf(rs.getString("margin_mode")),
                            CorePositionSide.valueOf(rs.getString("position_side")),
                            rs.getLong("signed_quantity_steps"),
                            rs.getLong("close_quantity_steps"),
                            rs.getLong("execution_price_ticks"),
                            rs.getLong("liquidation_fee_rate_ppm"),
                            rs.getLong("liquidation_fee_units"),
                            rs.getString("status"),
                            Instant.ofEpochMilli(rs.getLong("updated_at_epoch_ms")));
    private final JdbcClient jdbc;

    public CoreLiquidationProjectionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public ProjectionPage page(
            String productLine, Long userId, int limit, String cursor, String sort) {
        boolean desc = normalizeSort(sort);
        Cursor decoded = decodeCursor(cursor);
        String op = desc ? "<" : ">", dir = desc ? "DESC" : "ASC";
        var sql = new StringBuilder(SELECT_SQL);
        var args = new ArrayList<Object>(List.of(productLine));
        if (userId != null) {
            sql.append(" AND user_id = ?");
            args.add(userId);
        }
        if (decoded != null) {
            sql.append(" AND (updated_at_epoch_ms ")
                    .append(op)
                    .append(" ? OR (updated_at_epoch_ms = ? AND liquidation_id ")
                    .append(op)
                    .append(" ?))");
            args.addAll(
                    List.of(
                            decoded.updatedAtEpochMillis(),
                            decoded.updatedAtEpochMillis(),
                            decoded.liquidationId()));
        }
        sql.append(" ORDER BY updated_at_epoch_ms ")
                .append(dir)
                .append(", liquidation_id ")
                .append(dir)
                .append(" LIMIT ?");
        args.add(limit + 1);
        List<CoreLiquidationProjection> fetched =
                readAssociated(
                        sql.toString(),
                        "updated_at_epoch_ms " + dir + ",liquidation_id " + dir,
                        args.toArray());
        boolean hasMore = fetched.size() > limit;
        List<CoreLiquidationProjection> items =
                List.copyOf(hasMore ? fetched.subList(0, limit) : fetched);
        String nextCursor =
                hasMore
                        ? Base64.getUrlEncoder()
                                .withoutPadding()
                                .encodeToString(
                                        (items.getLast().updatedAt().toEpochMilli()
                                                        + ":"
                                                        + items.getLast().liquidationId())
                                                .getBytes(StandardCharsets.UTF_8))
                        : null;
        return new ProjectionPage(
                items, nextCursor, hasMore, desc ? "createdAt.desc" : "createdAt.asc");
    }

    public List<CoreLiquidationProjection> byLiquidationId(String productLine, long liquidationId) {
        Guards.rejectIf(liquidationId <= 0, "candidateId must be positive");
        return readAssociated(
                SELECT_SQL + " AND liquidation_id = ?",
                "liquidation_id",
                productLine,
                liquidationId);
    }

    private List<CoreLiquidationProjection> readAssociated(
            String sql, String orderBy, Object... values) {
        try {
            return jdbc.sql(sql + " ORDER BY " + orderBy)
                    .params(JdbcRows.parameters(values))
                    .query(ROW_MAPPER)
                    .list();
        } catch (DataAccessException failure) {
            throw new ReadViewUnavailableException("LIQUIDATION_READ_VIEW_UNAVAILABLE", failure);
        } catch (IllegalArgumentException invalid) {
            throw new ReadViewUnavailableException("LIQUIDATION_READ_VIEW_INVALID", invalid);
        }
    }

    private static boolean normalizeSort(String sort) {
        if (Guards.isBlank(sort) || "createdAt.desc".equals(sort.trim())) return true;
        if ("createdAt.asc".equals(sort.trim())) return false;
        throw new IllegalArgumentException("unsupported sort: " + sort);
    }

    private static Cursor decodeCursor(String cursor) {
        if (Guards.isBlank(cursor)) return null;
        try {
            String[] parts =
                    new String(Base64.getUrlDecoder().decode(cursor.trim()), StandardCharsets.UTF_8)
                            .split(":", 2);
            Guards.rejectIf(parts.length != 2, "invalid cursor");
            return new Cursor(Long.parseLong(parts[0]), Long.parseLong(parts[1]));
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("invalid cursor", ex);
        }
    }

    public record ProjectionPage(
            List<CoreLiquidationProjection> items,
            String nextCursor,
            boolean hasMore,
            String sort) {}

    private record Cursor(long updatedAtEpochMillis, long liquidationId) {}
}
