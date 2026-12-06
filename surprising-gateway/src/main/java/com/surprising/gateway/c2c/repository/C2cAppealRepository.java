package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cAdminRows.Appeal;
import com.surprising.gateway.c2c.model.C2cModels.C2cAppealTimeline;
import com.surprising.jpa.JpaSqlOperations;
import java.util.*;
import org.springframework.stereotype.Repository;

/** 只访问 c2c_appeals。 */
@Repository
public class C2cAppealRepository {
    private final JpaSqlOperations jdbc;

    public C2cAppealRepository(JpaSqlOperations jdbc) {
        this.jdbc = jdbc;
    }

    public List<C2cAppealTimeline> timeline(UUID orderId) {
        return jdbc.query(
                "SELECT appeal_id, opener_user_id, reason, status, decision, decision_reason,"
                        + " created_at, resolved_at FROM c2c_appeals WHERE order_id=? ORDER BY"
                        + " created_at",
                C2cAppealTimeline.class,
                orderId);
    }

    public Optional<UUID> openForOrder(UUID orderId) {
        return jdbc.queryOptional(
                "SELECT appeal_id FROM c2c_appeals WHERE order_id=? AND status IN"
                        + " ('OPEN','REVIEWING')",
                UUID.class,
                orderId);
    }

    public void insert(UUID id, UUID orderId, long opener, String previousStatus, String reason) {
        jdbc.update(
                "INSERT INTO c2c_appeals(appeal_id, order_id, opener_user_id,"
                        + " previous_order_status, reason) VALUES(?, ?, ?, ?, ?)",
                id,
                orderId,
                opener,
                previousStatus,
                reason);
    }

    public Optional<String> statusForUpdate(UUID id) {
        return jdbc.queryOptional(
                "SELECT status FROM c2c_appeals WHERE appeal_id=? FOR UPDATE", String.class, id);
    }

    public void resolve(
            UUID id, String decision, String reason, long administrator, long approvalId) {
        jdbc.update(
                "UPDATE c2c_appeals SET status='RESOLVED', decision=?, decision_reason=?,"
                        + " decided_by=?, approval_id=?, resolved_at=now() WHERE appeal_id=?",
                decision,
                reason,
                administrator,
                approvalId,
                id);
    }

    public Optional<UUID> orderId(UUID id) {
        return jdbc.queryOptional(
                "SELECT order_id FROM c2c_appeals WHERE appeal_id=?", UUID.class, id);
    }

    public List<Appeal> adminPage(String status, UUID orderId, int count, int offset) {
        return jdbc.query(
                """
                SELECT * FROM c2c_appeals WHERE (CAST(? AS text) IS NULL OR status=?) AND (CAST(? AS uuid) IS NULL OR order_id=?)
                ORDER BY created_at DESC, appeal_id DESC LIMIT ? OFFSET ?
                """,
                Appeal.class,
                status,
                status,
                orderId,
                orderId,
                count,
                offset);
    }
}
