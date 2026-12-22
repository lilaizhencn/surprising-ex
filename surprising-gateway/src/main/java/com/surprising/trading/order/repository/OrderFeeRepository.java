package com.surprising.trading.order.repository;

import com.surprising.jdbc.JdbcRows;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.*;
import com.surprising.trading.api.model.GatewayTradingModels.*;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.*;
import com.surprising.trading.order.model.OrderDomainModels.FeeSchedulePageQuery;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 订单费率仓储；只负责 {@code trading_fee_schedules} 单表读写。 */
@Repository
public class OrderFeeRepository {
    private static final RowMapper<FeeScheduleResponse> ROW_MAPPER =
            (rs, rowNum) ->
                    new FeeScheduleResponse(
                            rs.getLong("fee_schedule_id"),
                            ProductLine.valueOf(rs.getString("product_line")),
                            rs.getLong("user_id"),
                            rs.getString("instrument_id"),
                            rs.getLong("maker_fee_rate_ppm"),
                            rs.getLong("taker_fee_rate_ppm"),
                            FeeScheduleSourceType.valueOf(rs.getString("source_type")),
                            rs.getString("tier_code"),
                            rs.getString("reason"),
                            FeeScheduleStatus.valueOf(rs.getString("status")),
                            JdbcRows.toInstant(rs, "effective_time"),
                            JdbcRows.toInstant(rs, "expire_time"),
                            JdbcRows.toInstant(rs, "created_at"),
                            JdbcRows.toInstant(rs, "updated_at"));
    private final JdbcClient jdbc;

    public OrderFeeRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 启动恢复使用；下单热路径不得调用此方法。 */
    public List<FeeScheduleResponse> loadSnapshotSchedules(ProductLine productLine) {
        Guards.requireNonNull(productLine, "productLine is required");
        return jdbc.sql(
                        "SELECT * FROM trading_fee_schedules WHERE product_line = ? ORDER BY"
                                + " fee_schedule_id ASC")
                .params(productLine.name())
                .query(ROW_MAPPER)
                .list();
    }

    /** Kafka 费率事实的异步数据库投影；订单请求线程不调用。 */
    public void project(FeeScheduleResponse s) {
        Guards.rejectIf(
                s == null || s.productLine() == null || s.feeScheduleId() <= 0L, "费率投影事实无效");
        Instant now = s.updatedAt() == null ? Instant.now() : s.updatedAt();
        jdbc.sql(
                        """
                        INSERT INTO trading_fee_schedules (fee_schedule_id, product_line, user_id, instrument_id, maker_fee_rate_ppm, taker_fee_rate_ppm,
                          source_type, tier_code, reason, status, effective_time, expire_time, created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (fee_schedule_id) DO UPDATE SET
                          product_line = EXCLUDED.product_line, user_id = EXCLUDED.user_id, instrument_id = EXCLUDED.instrument_id,
                          maker_fee_rate_ppm = EXCLUDED.maker_fee_rate_ppm, taker_fee_rate_ppm = EXCLUDED.taker_fee_rate_ppm,
                          source_type = EXCLUDED.source_type, tier_code = EXCLUDED.tier_code, reason = EXCLUDED.reason,
                          status = EXCLUDED.status, effective_time = EXCLUDED.effective_time, expire_time = EXCLUDED.expire_time, updated_at = EXCLUDED.updated_at
                        WHERE trading_fee_schedules.updated_at IS NULL OR trading_fee_schedules.updated_at <= EXCLUDED.updated_at\
                        """)
                .params(
                        s.feeScheduleId(),
                        JdbcRows.enumName(s.productLine()),
                        s.userId(),
                        emptyToNull(s.instrumentId()),
                        s.makerFeeRatePpm(),
                        s.takerFeeRatePpm(),
                        (s.sourceType() == null
                                        ? FeeScheduleSourceType.USER_OVERRIDE
                                        : s.sourceType())
                                .name(),
                        emptyToNull(s.tierCode()),
                        s.reason(),
                        (s.status() == null ? FeeScheduleStatus.ACTIVE : s.status()).name(),
                        JdbcRows.timestamp(s.effectiveTime() == null ? now : s.effectiveTime()),
                        JdbcRows.timestamp(s.expireTime()),
                        JdbcRows.timestamp(s.createdAt() == null ? now : s.createdAt()),
                        JdbcRows.timestamp(now))
                .update();
    }

    public FeeScheduleQueryResponse querySchedulesPage(
            ProductLine productLine,
            long userId,
            String instrumentId,
            FeeScheduleStatus status,
            FeeSchedulePageQuery query) {
        Guards.requireNonNull(productLine, "productLine is required");
        int limit = query.limit();
        String statusName = Guards.enumName(status);
        String col =
                switch (query.order()) {
                    case UPDATED_DESC, UPDATED_ASC -> "updated_at";
                    case CREATED_DESC, CREATED_ASC -> "created_at";
                    case EFFECTIVE_DESC, EFFECTIVE_ASC -> "effective_time";
                };
        var sortSpec =
                new AdminCursorPage.SortSpec(
                        query.order().field(), col, "fee_schedule_id", query.order().descending());
        var cursor = query.after();
        List<Object> args =
                new ArrayList<>(List.of(productLine.name(), productLine.name(), userId, userId));
        args.add(instrumentId);
        args.add(instrumentId);
        args.add(statusName);
        args.add(statusName);
        AdminCursorPage.addCursorArgs(args, cursor);
        args.add(limit + 1);
        String sql =
                "SELECT * FROM trading_fee_schedules WHERE (CAST(? AS text) IS NULL OR product_line"
                        + " = ?) AND (? <= 0 OR user_id = ?) AND (CAST(? AS text) IS NULL OR"
                        + " instrument_id = ?) AND (CAST(? AS text) IS NULL OR status = ?)"
                        + AdminCursorPage.seekCondition(sortSpec, cursor)
                        + " ORDER BY %s %s, fee_schedule_id %s LIMIT ?"
                                .formatted(
                                        sortSpec.column(),
                                        sortSpec.directionSql(),
                                        sortSpec.directionSql());
        Function<FeeScheduleResponse, Instant> tsExtractor =
                switch (sortSpec.field()) {
                    case "createdAt" -> FeeScheduleResponse::createdAt;
                    case "effectiveTime" -> FeeScheduleResponse::effectiveTime;
                    case "updatedAt" -> FeeScheduleResponse::updatedAt;
                    default ->
                            throw new IllegalArgumentException(
                                    "unsupported sort: " + sortSpec.token());
                };
        var page =
                AdminCursorPage.page(
                        jdbc.sql(sql)
                                .params(JdbcRows.parameters(args.toArray()))
                                .query(JdbcRows.mapperFor(FeeScheduleResponse.class))
                                .list(),
                        limit,
                        sortSpec,
                        tsExtractor,
                        FeeScheduleResponse::feeScheduleId);
        return new FeeScheduleQueryResponse(
                page.items().size(),
                page.items(),
                page.nextCursor(),
                page.hasMore(),
                page.sort(),
                page.limit());
    }

    private static String emptyToNull(String v) {
        return Guards.isBlank(v) ? null : v.trim().toUpperCase();
    }
}
