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

/** 只负责 {@code gateway_user_aml_cases} 表。 */
@Repository
public class ComplianceAmlCaseRepository {
    private static final String COLS =
            "case_id, user_id, status, risk_score, source, summary, assigned_admin_user_id,"
                + " created_by_user_id, reviewed_by_user_id, reviewed_at, closed_at, created_at,"
                + " updated_at";
    private static final List<AdminCursorPage.SortSpec> SORTS =
            List.of(
                    new AdminCursorPage.SortSpec("updatedAt", "updated_at", "case_id", true),
                    new AdminCursorPage.SortSpec("updatedAt", "updated_at", "case_id", false),
                    new AdminCursorPage.SortSpec("createdAt", "created_at", "case_id", true),
                    new AdminCursorPage.SortSpec("createdAt", "created_at", "case_id", false));
    private final JdbcClient jdbc;

    public ComplianceAmlCaseRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<AmlCase> find(Long userId, String status, int limit) {
        return findPage(
                        userId,
                        status,
                        new AuthPageQuery(limit, null, AuthPageQuery.Order.UPDATED_DESC))
                .items();
    }

    public AdminCursorPage.CursorPage<AmlCase> findPage(
            Long userId, String status, AuthPageQuery pageQuery) {
        var sort = AuthCursorQueries.resolveSort(SORTS, pageQuery);
        Function<AmlCase, Instant> ts =
                "createdAt".equals(sort.field()) ? AmlCase::createdAt : AmlCase::updatedAt;
        return AuthCursorQueries.query(
                jdbc,
                "SELECT "
                        + COLS
                        + " FROM gateway_user_aml_cases WHERE (CAST(? AS text) IS NULL OR user_id ="
                        + " ?) AND (CAST(? AS text) IS NULL OR status = ?)",
                sort,
                pageQuery.after(),
                pageQuery.limit(),
                AmlCase.class,
                ts,
                AmlCase::caseId,
                userId,
                userId,
                status,
                status);
    }

    public AmlCase create(
            long userId, long adminUserId, AmlCaseCreateRequest request, Instant now) {
        return jdbc.sql(
                        "INSERT INTO gateway_user_aml_cases (user_id, status, risk_score, source,"
                            + " summary, assigned_admin_user_id, created_by_user_id, created_at,"
                            + " updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING "
                                + COLS)
                .params(
                        userId,
                        request.status(),
                        request.riskScore(),
                        request.source(),
                        request.summary(),
                        request.assignedAdminUserId(),
                        adminUserId,
                        JdbcRows.timestamp(now),
                        JdbcRows.timestamp(now))
                .query(JdbcRows.mapperFor(AmlCase.class))
                .single();
    }

    public Optional<AmlCase> updateStatus(
            long caseId,
            long adminUserId,
            String status,
            Integer riskScore,
            Instant closedAt,
            Instant now) {
        return jdbc.sql(
                        "UPDATE gateway_user_aml_cases SET status = ?, risk_score = COALESCE(?,"
                            + " risk_score), reviewed_by_user_id = ?, reviewed_at = ?, closed_at ="
                            + " COALESCE(?, closed_at), updated_at = ? WHERE case_id = ? RETURNING "
                                + COLS)
                .params(
                        status,
                        riskScore,
                        adminUserId,
                        JdbcRows.timestamp(now),
                        JdbcRows.timestamp(closedAt),
                        JdbcRows.timestamp(now),
                        caseId)
                .query(JdbcRows.mapperFor(AmlCase.class))
                .optional();
    }
}
