package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.AdminCursorPage;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只负责 {@code gateway_user_risk_tags} 表。 */
@Repository
public class ComplianceRiskTagRepository {
    private static final String COLS =
            "tag_id, user_id, tag_code, severity, status, source, reason, created_by_user_id,"
                    + " resolved_by_user_id, created_at, resolved_at, updated_at";
    private static final List<AdminCursorPage.SortSpec> SORTS =
            List.of(
                    new AdminCursorPage.SortSpec("createdAt", "created_at", "tag_id", true),
                    new AdminCursorPage.SortSpec("createdAt", "created_at", "tag_id", false),
                    new AdminCursorPage.SortSpec("updatedAt", "updated_at", "tag_id", true),
                    new AdminCursorPage.SortSpec("updatedAt", "updated_at", "tag_id", false));
    private final JdbcClient jdbc;

    public ComplianceRiskTagRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<RiskTag> find(Long userId, String status, int limit) {
        return findPage(
                        userId,
                        status,
                        new AuthPageQuery(limit, null, AuthPageQuery.Order.CREATED_DESC))
                .items();
    }

    public AdminCursorPage.CursorPage<RiskTag> findPage(
            Long userId, String status, AuthPageQuery pageQuery) {
        var sort = AuthCursorQueries.resolveSort(SORTS, pageQuery);
        Function<RiskTag, Instant> ts =
                "createdAt".equals(sort.field()) ? RiskTag::createdAt : RiskTag::updatedAt;
        return AuthCursorQueries.query(
                jdbc,
                "SELECT "
                        + COLS
                        + " FROM gateway_user_risk_tags WHERE (CAST(? AS text) IS NULL OR user_id ="
                        + " ?) AND (CAST(? AS text) IS NULL OR status = ?)",
                sort,
                pageQuery.after(),
                pageQuery.limit(),
                RiskTag.class,
                ts,
                RiskTag::tagId,
                userId,
                userId,
                status,
                status);
    }

    public RiskTag create(
            long userId, long adminUserId, RiskTagCreateRequest request, Instant now) {
        return jdbc.sql(
                        "INSERT INTO gateway_user_risk_tags (user_id, tag_code, severity, status,"
                            + " source, reason, created_by_user_id, created_at, updated_at) VALUES"
                            + " (?, ?, ?, 'ACTIVE', ?, ?, ?, ?, ?) RETURNING "
                                + COLS)
                .params(
                        userId,
                        request.tagCode(),
                        request.severity(),
                        request.source(),
                        request.reason(),
                        adminUserId,
                        JdbcRows.timestamp(now),
                        JdbcRows.timestamp(now))
                .query(JdbcRows.mapperFor(RiskTag.class))
                .single();
    }

    public Optional<RiskTag> resolve(long tagId, long adminUserId, Instant now) {
        return jdbc.sql(
                        "UPDATE gateway_user_risk_tags SET status = 'RESOLVED', resolved_by_user_id"
                            + " = ?, resolved_at = ?, updated_at = ? WHERE tag_id = ? RETURNING "
                                + COLS)
                .params(adminUserId, JdbcRows.timestamp(now), JdbcRows.timestamp(now), tagId)
                .query(JdbcRows.mapperFor(RiskTag.class))
                .optional();
    }
}
