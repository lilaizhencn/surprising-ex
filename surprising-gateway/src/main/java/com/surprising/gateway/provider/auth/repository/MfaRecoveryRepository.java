package com.surprising.gateway.provider.auth.repository;

import com.surprising.jpa.JpaSqlOperations;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Repository;

@Repository
public class MfaRecoveryRepository {
    private static final String COLS =
            "request_id, user_id, status, reason, submitted_at, reviewed_by_user_id, reviewed_at,"
                    + " decision_reason, updated_at";
    private final JpaSqlOperations jdbc;

    public MfaRecoveryRepository(JpaSqlOperations jdbc) {
        this.jdbc = jdbc;
    }

    public RecoveryRequest create(long userId, String reason, Instant now) {
        return jdbc.queryForObject(
                "INSERT INTO gateway_mfa_recovery_requests(user_id, status, reason, submitted_at,"
                        + " updated_at) VALUES (?, 'PENDING', ?, ?, ?) RETURNING "
                        + COLS,
                RecoveryRequest.class,
                userId,
                reason,
                now,
                now);
    }

    public List<RecoveryRequest> pending() {
        return jdbc.query(
                "SELECT "
                        + COLS
                        + " FROM gateway_mfa_recovery_requests WHERE status = 'PENDING' ORDER BY"
                        + " submitted_at ASC, request_id ASC LIMIT 500",
                RecoveryRequest.class);
    }

    public RecoveryRequest decide(
            long requestId, long adminUserId, boolean approved, String reason, Instant now) {
        return jdbc.queryOptional(
                        """
                        UPDATE gateway_mfa_recovery_requests
                           SET status = ?, reviewed_by_user_id = ?, reviewed_at = ?, decision_reason = ?, updated_at = ?
                         WHERE request_id = ? AND status = 'PENDING' RETURNING\
                        """
                                + " "
                                + COLS,
                        RecoveryRequest.class,
                        approved ? "APPROVED" : "REJECTED",
                        adminUserId,
                        now,
                        reason,
                        now,
                        requestId)
                .orElseThrow(() ->
                        new IllegalArgumentException("pending MFA recovery request not found"));
    }

    public boolean hasPending(long userId) {
        return Boolean.TRUE.equals(
                jdbc.queryForObject(
                        "SELECT EXISTS(SELECT 1 FROM gateway_mfa_recovery_requests WHERE user_id ="
                                + " ? AND status = 'PENDING')",
                        Boolean.class,
                        userId));
    }

    public RecoveryRequest latestForUser(long userId) {
        return jdbc.queryOptional(
                        "SELECT "
                                + COLS
                                + " FROM gateway_mfa_recovery_requests WHERE user_id = ? ORDER BY"
                                + " submitted_at DESC, request_id DESC LIMIT 1",
                        RecoveryRequest.class,
                        userId)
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
