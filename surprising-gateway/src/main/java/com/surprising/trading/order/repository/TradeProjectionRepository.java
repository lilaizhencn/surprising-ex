package com.surprising.trading.order.repository;

import com.surprising.jdbc.JdbcRows;
import com.surprising.product.api.ProductLine;
import com.surprising.product.api.utils.InstrumentIds;
import com.surprising.realtime.api.exception.ReadViewUnavailableException;
import com.surprising.trading.api.model.*;
import com.surprising.trading.api.model.GatewayTradingModels.*;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.order.model.TradeReadCursor;
import com.surprising.trading.order.utils.TradeReadCursors;
import java.time.Instant;
import java.util.*;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** User fills and admin history read the realtime-owned committed execution table only. */
@Repository
public class TradeProjectionRepository {
    private static final String OWN_FILLS_SQL =
            """
            SELECT * FROM (
              SELECT trade_id, instrument_id, price_ticks, quantity_steps, occurred_at_epoch_ms,
                     export_sequence, execution_index,
                     taker_order_id AS order_id, taker_side AS side,
                     taker_position_side AS position_side, taker_fee_rate_ppm AS fee_rate_ppm,
                     'TAKER' AS liquidity_role
                FROM trading_trades WHERE product_line = ? AND taker_user_id = ?
              UNION ALL
              SELECT trade_id, instrument_id, price_ticks, quantity_steps, occurred_at_epoch_ms,
                     export_sequence, execution_index,
                     maker_order_id AS order_id,
                     CASE taker_side WHEN 'BUY' THEN 'SELL' WHEN 'SELL' THEN 'BUY' END AS side,
                     maker_position_side AS position_side, maker_fee_rate_ppm AS fee_rate_ppm,
                     'MAKER' AS liquidity_role
                FROM trading_trades WHERE product_line = ? AND maker_user_id = ?
            ) own_fills
            WHERE (CAST(? AS text) IS NULL OR instrument_id = ?)
              AND (CAST(? AS bigint) IS NULL OR order_id = ?)
              AND (CAST(? AS bigint) IS NULL OR occurred_at_epoch_ms >= ?)
              AND (CAST(? AS bigint) IS NULL OR occurred_at_epoch_ms <= ?)
              AND (
                CAST(? AS bigint) IS NULL
                OR (occurred_at_epoch_ms, export_sequence, execution_index, liquidity_role)
                   < (CAST(? AS bigint), CAST(? AS bigint), CAST(? AS integer), CAST(? AS text))
              )
            ORDER BY occurred_at_epoch_ms DESC, export_sequence DESC, execution_index DESC,
                     liquidity_role DESC
            LIMIT ?
            """;
    private static final String ADMIN_SEARCH_DESC_SQL =
            """
            SELECT * FROM trading_trades
            WHERE product_line = ?
              AND (
                (CAST(? AS bigint) IS NULL AND CAST(? AS bigint) IS NULL)
                OR (CAST(? AS bigint) IS NOT NULL AND CAST(? AS bigint) IS NOT NULL
                    AND ((taker_user_id = ? AND taker_order_id = ?)
                         OR (maker_user_id = ? AND maker_order_id = ?)))
                OR (CAST(? AS bigint) IS NOT NULL AND CAST(? AS bigint) IS NULL
                    AND (taker_user_id = ? OR maker_user_id = ?))
                OR (CAST(? AS bigint) IS NULL AND CAST(? AS bigint) IS NOT NULL
                    AND (taker_order_id = ? OR maker_order_id = ?))
              )
              AND (CAST(? AS text) IS NULL OR instrument_id = ?)
              AND (
                CAST(? AS bigint) IS NULL
                OR (occurred_at_epoch_ms, export_sequence, execution_index)
                   < (CAST(? AS bigint), CAST(? AS bigint), CAST(? AS integer))
              )
            ORDER BY occurred_at_epoch_ms DESC, export_sequence DESC, execution_index DESC
            LIMIT ?
            """;
    private static final String ADMIN_SEARCH_ASC_SQL =
            """
            SELECT * FROM trading_trades
            WHERE product_line = ?
              AND (
                (CAST(? AS bigint) IS NULL AND CAST(? AS bigint) IS NULL)
                OR (CAST(? AS bigint) IS NOT NULL AND CAST(? AS bigint) IS NOT NULL
                    AND ((taker_user_id = ? AND taker_order_id = ?)
                         OR (maker_user_id = ? AND maker_order_id = ?)))
                OR (CAST(? AS bigint) IS NOT NULL AND CAST(? AS bigint) IS NULL
                    AND (taker_user_id = ? OR maker_user_id = ?))
                OR (CAST(? AS bigint) IS NULL AND CAST(? AS bigint) IS NOT NULL
                    AND (taker_order_id = ? OR maker_order_id = ?))
              )
              AND (CAST(? AS text) IS NULL OR instrument_id = ?)
              AND (
                CAST(? AS bigint) IS NULL
                OR (occurred_at_epoch_ms, export_sequence, execution_index)
                   > (CAST(? AS bigint), CAST(? AS bigint), CAST(? AS integer))
              )
            ORDER BY occurred_at_epoch_ms ASC, export_sequence ASC, execution_index ASC
            LIMIT ?
            """;
    private final JdbcClient jdbc;

    public TradeProjectionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public TradeFillQueryResponse ownFills(
            ProductLine product,
            long userId,
            String instrumentId,
            Long orderId,
            Long startTime,
            Long endTime,
            int limit,
            TradeReadCursor.Fill after) {
        Long cursorTime = after == null ? null : after.time();
        Long cursorPos = after == null ? null : after.position();
        Integer cursorIdx = after == null ? null : after.index();
        String cursorRole = after == null ? null : after.role();
        var values =
                readAssociated(
                        OWN_FILLS_SQL,
                        (rs, row) -> {
                            try {
                                var fill =
                                        new TradeFillResponse(
                                                rs.getString("trade_id"),
                                                product,
                                                rs.getString("instrument_id"),
                                                rs.getLong("order_id"),
                                                OrderSide.valueOf(rs.getString("side")),
                                                PositionSide.valueOf(rs.getString("position_side")),
                                                rs.getString("liquidity_role"),
                                                rs.getLong("price_ticks"),
                                                rs.getLong("quantity_steps"),
                                                rs.getLong("fee_rate_ppm"),
                                                Instant.ofEpochMilli(
                                                        rs.getLong("occurred_at_epoch_ms")));
                                long seq = rs.getLong("export_sequence");
                                int idx = rs.getInt("execution_index");
                                if (fill.tradeId() == null
                                        || !fill.tradeId().startsWith(product.name() + ":")
                                        || !InstrumentIds.valid(fill.instrumentId())
                                        || fill.orderId() <= 0
                                        || fill.priceTicks() <= 0
                                        || fill.quantitySteps() <= 0
                                        || fill.feeRatePpm() < -1_000_000
                                        || fill.feeRatePpm() > 1_000_000
                                        || fill.eventTime().toEpochMilli() <= 0
                                        || seq <= 0
                                        || idx < 0)
                                    throw new IllegalStateException(
                                            "invalid committed private fill");
                                return new ProjectedFill(fill, seq, idx);
                            } catch (RuntimeException invalid) {
                                throw new ReadViewUnavailableException(
                                        "TRADE_READ_VIEW_INVALID", invalid);
                            }
                        },
                        product.name(),
                        userId,
                        product.name(),
                        userId,
                        instrumentId,
                        instrumentId,
                        orderId,
                        orderId,
                        startTime,
                        startTime,
                        endTime,
                        endTime,
                        cursorTime,
                        cursorTime,
                        cursorPos,
                        cursorIdx,
                        cursorRole,
                        limit + 1);
        boolean more = values.size() > limit;
        var page = more ? values.subList(0, limit) : values;
        var last = page.isEmpty() ? null : page.getLast();
        String next =
                !more
                        ? null
                        : TradeReadCursors.encode(
                                new TradeReadCursor.Fill(
                                        last.fill().eventTime().toEpochMilli(),
                                        last.sequence(),
                                        last.index(),
                                        last.fill().liquidityRole()));
        return new TradeFillQueryResponse(
                userId,
                product,
                page.size(),
                page.stream().map(ProjectedFill::fill).toList(),
                next,
                more,
                "eventTime.desc",
                limit);
    }

    private record ProjectedFill(TradeFillResponse fill, long sequence, int index) {}

    public AdminTradeQueryResponse search(
            ProductLine product,
            Long userId,
            String instrumentId,
            Long orderId,
            int limit,
            TradeReadCursor.Execution after,
            boolean ascending) {
        Long cursorTime = after == null ? null : after.time();
        Long cursorPos = after == null ? null : after.position();
        Integer cursorIdx = after == null ? null : after.index();
        var values =
                readAssociated(
                        ascending ? ADMIN_SEARCH_ASC_SQL : ADMIN_SEARCH_DESC_SQL,
                        (rs, row) -> {
                            try {
                                var v =
                                        new AdminTradeResponse(
                                                rs.getString("trade_id"),
                                                product,
                                                rs.getString("instrument_id"),
                                                OrderSide.valueOf(rs.getString("taker_side")),
                                                PositionSide.valueOf(
                                                        rs.getString("taker_position_side")),
                                                PositionSide.valueOf(
                                                        rs.getString("maker_position_side")),
                                                rs.getLong("price_ticks"),
                                                rs.getLong("quantity_steps"),
                                                rs.getLong("taker_order_id"),
                                                rs.getLong("maker_order_id"),
                                                rs.getLong("taker_user_id"),
                                                rs.getLong("maker_user_id"),
                                                rs.getLong("taker_fee_rate_ppm"),
                                                rs.getLong("maker_fee_rate_ppm"),
                                                Instant.ofEpochMilli(
                                                        rs.getLong("occurred_at_epoch_ms")),
                                                rs.getLong("export_sequence"),
                                                rs.getInt("execution_index"));
                                if (v.tradeId() == null
                                        || !v.tradeId().startsWith(product.name() + ":")
                                        || v.priceTicks() <= 0
                                        || v.quantitySteps() <= 0
                                        || v.takerUserId() <= 0
                                        || v.makerUserId() <= 0
                                        || v.takerOrderId() <= 0
                                        || v.makerOrderId() <= 0
                                        || v.clusterPosition() <= 0
                                        || v.executionIndex() < 0
                                        || v.eventTime().toEpochMilli() <= 0)
                                    throw new IllegalStateException("invalid committed execution");
                                return v;
                            } catch (RuntimeException invalid) {
                                throw new ReadViewUnavailableException(
                                        "TRADE_READ_VIEW_INVALID", invalid);
                            }
                        },
                        product.name(),
                        userId,
                        orderId,
                        userId,
                        orderId,
                        userId,
                        orderId,
                        userId,
                        orderId,
                        userId,
                        orderId,
                        userId,
                        userId,
                        userId,
                        orderId,
                        orderId,
                        orderId,
                        instrumentId,
                        instrumentId,
                        cursorTime,
                        cursorTime,
                        cursorPos,
                        cursorIdx,
                        limit + 1);
        boolean more = values.size() > limit;
        var page = List.copyOf(more ? values.subList(0, limit) : values);
        var last = page.isEmpty() ? null : page.getLast();
        String next =
                !more
                        ? null
                        : TradeReadCursors.encode(
                                new TradeReadCursor.Execution(
                                        last.eventTime().toEpochMilli(),
                                        last.clusterPosition(),
                                        last.executionIndex()));
        return new AdminTradeQueryResponse(
                product,
                page.size(),
                page,
                next,
                more,
                ascending ? "eventTime.asc" : "eventTime.desc",
                limit);
    }

    public long sumUserVolumeUsdSince(long userId, long sinceEpochMs) {
        Number sum =
                jdbc.sql(
                                "SELECT COALESCE(SUM((price_ticks::numeric *"
                                    + " quantity_steps::numeric) / 10000.0), 0) FROM trading_trades"
                                    + " WHERE (taker_user_id = ? OR maker_user_id = ?) AND"
                                    + " occurred_at_epoch_ms >= ?")
                        .params(userId, userId, sinceEpochMs)
                        .query(JdbcRows.mapperFor(Number.class))
                        .single();
        return sum != null ? sum.longValue() : 0L;
    }

    private <T> List<T> readAssociated(String sql, RowMapper<T> mapper, Object... values) {
        try {
            return jdbc.sql(sql)
                    .params(JdbcRows.parameters(values))
                    .query(mapper)
                    .list();
        } catch (DataAccessException unavailable) {
            throw new ReadViewUnavailableException("TRADE_READ_VIEW_UNAVAILABLE", unavailable);
        }
    }
}
