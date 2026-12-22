package com.surprising.gateway.provider.legal.repository;

import com.surprising.gateway.provider.legal.model.LegalModels.*;
import com.surprising.jdbc.JdbcRows;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

/**
 * Only reads/writes gateway_legal_audit; mandatory audit failure rolls back the business
 * transaction.
 */
@Repository
@RequiredArgsConstructor
public class LegalAuditRepository {
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public void append(Revision revision, String action, long actor, String reason, Instant now) {
        jdbc.sql(
                        "INSERT INTO"
                            + " gateway_legal_audit(revision_id,action,admin_user_id,reason,snapshot,created_at)"
                            + " VALUES (?,?,?,?,?::jsonb,?)")
                .params(
                        revision.revisionId(),
                        action,
                        actor,
                        reason,
                        json.writeValueAsString(revision),
                        JdbcRows.timestamp(now))
                .update();
    }

    public List<Audit> list(long id) {
        return jdbc.sql(
                        "SELECT * FROM gateway_legal_audit WHERE revision_id=? ORDER BY audit_id"
                                + " DESC LIMIT 100")
                .params(id)
                .query(JdbcRows.mapperFor(Audit.class))
                .list();
    }
}
