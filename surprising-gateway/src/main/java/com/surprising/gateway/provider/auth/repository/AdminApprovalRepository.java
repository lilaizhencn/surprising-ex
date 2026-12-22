package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.AdminCursorPage;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只负责 {@code gateway_admin_approval_requests} 表。 */
@Repository
public class AdminApprovalRepository {
    private static final String COLS =
            "approval_id, requester_user_id, requester_username, approver_user_id,"
                + " approver_username, service, http_method, request_path, query_string,"
                + " request_body_sha256, reason, decision_reason, status, requested_at, expires_at,"
                + " decided_at, consumed_at";
    private static final List<AdminCursorPage.SortSpec> SORTS =
            List.of(
                    new AdminCursorPage.SortSpec(
                            "requestedAt", "requested_at", "approval_id", true),
                    new AdminCursorPage.SortSpec(
                            "requestedAt", "requested_at", "approval_id", false));
    private final JdbcClient jdbc;

    public AdminApprovalRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public AdminApprovalResponse insert(
            long requesterUserId,
            String requesterUsername,
            AdminApprovalCommand command,
            Instant now,
            Instant expiresAt) {
        return jdbc.sql(
                        "INSERT INTO gateway_admin_approval_requests (requester_user_id,"
                            + " requester_username, service, http_method, request_path,"
                            + " query_string, request_body_sha256, reason, status, requested_at,"
                            + " expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', ?, ?)"
                            + " RETURNING "
                                + COLS)
                .params(
                        requesterUserId,
                        requesterUsername,
                        command.service(),
                        command.httpMethod(),
                        command.requestPath(),
                        command.queryString(),
                        command.requestBodySha256(),
                        command.reason(),
                        JdbcRows.timestamp(now),
                        JdbcRows.timestamp(expiresAt))
                .query(JdbcRows.mapperFor(AdminApprovalResponse.class))
                .single();
    }

    public AdminApprovalResponse markConsumed(long approvalId, Instant now) {
        return jdbc.sql(
                        "UPDATE gateway_admin_approval_requests SET status = 'CONSUMED',"
                                + " consumed_at = ? WHERE approval_id = ? RETURNING "
                                + COLS)
                .params(JdbcRows.timestamp(now), approvalId)
                .query(JdbcRows.mapperFor(AdminApprovalResponse.class))
                .single();
    }

    public List<AdminApprovalResponse> approvals(
            String status, Long requesterUserId, Long approverUserId, String service, int limit) {
        return approvalPage(
                        status,
                        requesterUserId,
                        approverUserId,
                        service,
                        new AuthPageQuery(limit, null, AuthPageQuery.Order.REQUESTED_DESC))
                .items();
    }

    public AdminCursorPage.CursorPage<AdminApprovalResponse> approvalPage(
            String status,
            Long requesterUserId,
            Long approverUserId,
            String service,
            AuthPageQuery pageQuery) {
        String baseSql =
                "SELECT "
                        + COLS
                        + " FROM gateway_admin_approval_requests WHERE (CAST(? AS text) IS NULL OR"
                        + " status = ?) AND (CAST(? AS text) IS NULL OR requester_user_id = ?) AND"
                        + " (CAST(? AS text) IS NULL OR approver_user_id = ?) AND (CAST(? AS text)"
                        + " IS NULL OR service = ?)";
        return AuthCursorQueries.query(
                jdbc,
                baseSql,
                AuthCursorQueries.resolveSort(SORTS, pageQuery),
                pageQuery.after(),
                pageQuery.limit(),
                AdminApprovalResponse.class,
                AdminApprovalResponse::requestedAt,
                AdminApprovalResponse::approvalId,
                status,
                status,
                requesterUserId,
                requesterUserId,
                approverUserId,
                approverUserId,
                service,
                service);
    }

    public AdminApprovalResponse updateDecision(
            long approvalId,
            long approverUserId,
            String approverUsername,
            String status,
            String reason,
            Instant now) {
        return jdbc.sql(
                        "UPDATE gateway_admin_approval_requests SET status = ?, approver_user_id ="
                            + " ?, approver_username = ?, decision_reason = ?, decided_at = ? WHERE"
                            + " approval_id = ? RETURNING "
                                + COLS)
                .params(
                        status,
                        approverUserId,
                        approverUsername,
                        reason,
                        JdbcRows.timestamp(now),
                        approvalId)
                .query(JdbcRows.mapperFor(AdminApprovalResponse.class))
                .single();
    }

    public Optional<AdminApprovalResponse> findForUpdate(long approvalId) {
        return jdbc.sql(
                        "SELECT "
                                + COLS
                                + " FROM gateway_admin_approval_requests WHERE approval_id = ? FOR"
                                + " UPDATE")
                .params(approvalId)
                .query(JdbcRows.mapperFor(AdminApprovalResponse.class))
                .optional();
    }
}
