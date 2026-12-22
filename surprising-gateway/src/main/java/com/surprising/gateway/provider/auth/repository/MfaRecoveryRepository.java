package com.surprising.gateway.provider.auth.repository;

import com.surprising.jdbc.JdbcRows;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class MfaRecoveryRepository {
    private static final String COLS =
            "request_id, user_id, status, reason, submitted_at, reviewed_by_user_id, reviewed_at,"
                    + " decision_reason, updated_at";
    private final JdbcClient jdbc;

    public MfaRecoveryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public RecoveryRequest create(long userId, String reason, Instant now) {
        return jdbc.sql(
                        "INSERT INTO gateway_mfa_recovery_requests(user_id, status, reason,"
                            + " submitted_at, updated_at) VALUES (?, 'PENDING', ?, ?, ?) RETURNING "
                                + COLS)
                .params(userId, reason, JdbcRows.timestamp(now), JdbcRows.timestamp(now))
                .query(JdbcRows.mapperFor(RecoveryRequest.class))
                .single();
    }

    public List<RecoveryRequest> pending() {
        return jdbc.sql(
                        "SELECT "
                                + COLS
                                + " FROM gateway_mfa_recovery_requests WHERE status = 'PENDING'"
                                + " ORDER BY submitted_at ASC, request_id ASC LIMIT 500")
                .query(JdbcRows.mapperFor(RecoveryRequest.class))
                .list();
    }

    public RecoveryRequest decide(
            long requestId, long adminUserId, boolean approved, String reason, Instant now) {
        return jdbc.sql(
                        """
                        UPDATE gateway_mfa_recovery_requests
                           SET status = ?, reviewed_by_user_id = ?, reviewed_at = ?, decision_reason = ?, updated_at = ?
                         WHERE request_id = ? AND status = 'PENDING' RETURNING\
                        """
                                + " "
                                + COLS)
                .params(
                        approved ? "APPROVED" : "REJECTED",
                        adminUserId,
                        JdbcRows.timestamp(now),
                        reason,
                        JdbcRows.timestamp(now),
                        requestId)
                .query(JdbcRows.mapperFor(RecoveryRequest.class))
                .optional()
                .orElseThrow(() ->
                        new IllegalArgumentException("pending MFA recovery request not found"));
    }

    public boolean hasPending(long userId) {
        return Boolean.TRUE.equals(
                jdbc.sql(
                                "SELECT EXISTS(SELECT 1 FROM gateway_mfa_recovery_requests WHERE"
                                        + " user_id = ? AND status = 'PENDING')")
                        .params(userId)
                        .query(Boolean.class)
                        .single());
    }

    public RecoveryRequest latestForUser(long userId) {
        return jdbc.sql(
                        "SELECT "
                                + COLS
                                + " FROM gateway_mfa_recovery_requests WHERE user_id = ? ORDER BY"
                                + " submitted_at DESC, request_id DESC LIMIT 1")
                .params(userId)
                .query(JdbcRows.mapperFor(RecoveryRequest.class))
                .optional()
                .orElse(null);
    }

    public record RecoveryRequest(
            long requestId,
            long userId,
            String status,
            String reason,
            Instant submittedAt,
            Long reviewedByUserId,
            Instant reviewedAt,
            String decisionReason,
            Instant updatedAt) {}
}
