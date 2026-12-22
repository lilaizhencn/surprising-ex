package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cAdminRows.Appeal;
import com.surprising.gateway.c2c.model.C2cModels.C2cAppealTimeline;
import com.surprising.jdbc.JdbcRows;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只访问 c2c_appeals。 */
@Repository
public class C2cAppealRepository {
    private final JdbcClient jdbc;

    public C2cAppealRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<C2cAppealTimeline> timeline(UUID orderId) {
        return jdbc.sql(
                        "SELECT appeal_id, opener_user_id, reason, status, decision,"
                                + " decision_reason, created_at, resolved_at FROM c2c_appeals WHERE"
                                + " order_id=? ORDER BY created_at")
                .params(orderId)
                .query(JdbcRows.mapperFor(C2cAppealTimeline.class))
                .list();
    }

    public Optional<UUID> openForOrder(UUID orderId) {
        return jdbc.sql(
                        "SELECT appeal_id FROM c2c_appeals WHERE order_id=? AND status IN"
                                + " ('OPEN','REVIEWING')")
                .params(orderId)
                .query(UUID.class)
                .optional();
    }

    public void insert(UUID id, UUID orderId, long opener, String previousStatus, String reason) {
        jdbc.sql(
                        "INSERT INTO c2c_appeals(appeal_id, order_id, opener_user_id,"
                                + " previous_order_status, reason) VALUES(?, ?, ?, ?, ?)")
                .params(id, orderId, opener, previousStatus, reason)
                .update();
    }

    public Optional<String> statusForUpdate(UUID id) {
        return jdbc.sql("SELECT status FROM c2c_appeals WHERE appeal_id=? FOR UPDATE")
                .params(id)
                .query(String.class)
                .optional();
    }

    public void resolve(
            UUID id, String decision, String reason, long administrator, long approvalId) {
        jdbc.sql(
                        "UPDATE c2c_appeals SET status='RESOLVED', decision=?, decision_reason=?,"
                            + " decided_by=?, approval_id=?, resolved_at=now() WHERE appeal_id=?")
                .params(decision, reason, administrator, approvalId, id)
                .update();
    }

    public Optional<UUID> orderId(UUID id) {
        return jdbc.sql("SELECT order_id FROM c2c_appeals WHERE appeal_id=?")
                .params(id)
                .query(UUID.class)
                .optional();
    }

    public List<Appeal> adminPage(String status, UUID orderId, int count, int offset) {
        return jdbc.sql(
                        """
                        SELECT * FROM c2c_appeals WHERE (CAST(? AS text) IS NULL OR status=?) AND (CAST(? AS uuid) IS NULL OR order_id=?)
                        ORDER BY created_at DESC, appeal_id DESC LIMIT ? OFFSET ?
                        """)
                .params(status, status, orderId, orderId, count, offset)
                .query(JdbcRows.mapperFor(Appeal.class))
                .list();
    }
}
