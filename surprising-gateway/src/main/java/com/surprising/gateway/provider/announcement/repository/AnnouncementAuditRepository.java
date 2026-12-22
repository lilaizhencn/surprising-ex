package com.surprising.gateway.provider.announcement.repository;

import com.surprising.gateway.provider.announcement.model.AnnouncementModels.*;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

/** 只访问gateway_announcement_audit；快照由Service聚合，本类负责JSON持久化。 */
@Repository
@RequiredArgsConstructor
public class AnnouncementAuditRepository {
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public List<AuditEntry> list(long id) {
        return jdbc.sql(
                        """
                        SELECT audit_id, announcement_id, action, admin_user_id, admin_username, reason, snapshot::text AS snapshot, created_at
                          FROM gateway_announcement_audit WHERE announcement_id = ? ORDER BY audit_id DESC LIMIT 200\
                        """)
                .params(id)
                .query(JdbcRows.mapperFor(AuditEntry.class))
                .list();
    }

    public void append(
            Announcement snapshot,
            String action,
            long actorId,
            String username,
            String reason,
            Instant now) {
        jdbc.sql(
                        """
                        INSERT INTO gateway_announcement_audit(announcement_id,action,admin_user_id,admin_username,reason,snapshot,created_at)
                        VALUES (?,?,?,?,?,?::jsonb,?)\
                        """)
                .params(
                        snapshot.announcementId(),
                        action,
                        actorId,
                        username,
                        Guards.isBlank(reason) ? null : reason,
                        json.writeValueAsString(snapshot),
                        JdbcRows.timestamp(now))
                .update();
    }
}
