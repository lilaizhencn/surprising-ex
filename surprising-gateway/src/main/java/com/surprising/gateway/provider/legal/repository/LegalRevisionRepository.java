package com.surprising.gateway.provider.legal.repository;

import com.surprising.gateway.provider.legal.model.LegalDocumentType;
import com.surprising.gateway.provider.legal.model.LegalModels.*;
import com.surprising.jdbc.JdbcRows;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Only writes gateway_legal_revisions. Publication is serialized per document type. */
@Repository
public class LegalRevisionRepository {
    private final JdbcClient jdbc;

    public LegalRevisionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void lockType(LegalDocumentType type) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:lockKey, 0))")
                .param("lockKey", "surprising/legal/" + type.name())
                .query(rs -> {});
    }

    public List<Long> currentAccountRevisionIds() {
        return jdbc.sql(
                        """
                        SELECT r.revision_id FROM gateway_legal_revisions r
                        WHERE r.status='PUBLISHED'
                        AND r.document_type IN ('USER_AGREEMENT','PRIVACY_POLICY')
                        AND EXISTS(SELECT 1 FROM gateway_legal_translations t
                        WHERE t.revision_id=r.revision_id
                        AND t.locale='en-US')
                        ORDER BY r.document_type
                        """)
                .query(Long.class)
                .list();
    }

    public long create(Content c, long actor, Instant now) {
        return jdbc.sql(
                        """
                        INSERT INTO gateway_legal_revisions(document_type, revision_label, created_by, updated_by, created_at, updated_at)
                        VALUES (:docType, :label, :actor, :actor, :now, :now) RETURNING revision_id
                        """)
                .param("docType", c.type().name())
                .param("label", c.revisionLabel())
                .param("actor", actor)
                .param("now", JdbcRows.timestamp(now))
                .query(Long.class)
                .single();
    }

    @Transactional
    public boolean update(long id, long version, Content c, long actor, Instant now) {
        return jdbc.sql(
                                """
                                UPDATE gateway_legal_revisions
                                SET revision_label = :label, version = version + 1, updated_by = :actor, updated_at = :now
                                WHERE revision_id = :id
                                AND version = :version
                                AND status = 'DRAFT'
                                AND document_type = :docType
                                """)
                        .param("id", id)
                        .param("version", version)
                        .param("docType", c.type().name())
                        .param("label", c.revisionLabel())
                        .param("actor", actor)
                        .param("now", JdbcRows.timestamp(now))
                        .update()
                == 1;
    }

    @Transactional
    public void supersedeCurrent(LegalDocumentType type, long actor, Instant now) {
        jdbc.sql(
                        """
                        UPDATE gateway_legal_revisions
                        SET status = 'SUPERSEDED', version = version + 1, updated_by = :actor, updated_at = :now
                        WHERE document_type = :docType
                        AND status = 'PUBLISHED'
                        """)
                .param("docType", type.name())
                .param("actor", actor)
                .param("now", JdbcRows.timestamp(now))
                .update();
    }

    @Transactional
    public boolean publish(long id, long version, long actor, Instant now) {
        return jdbc.sql(
                                """
                                UPDATE gateway_legal_revisions
                                SET status = 'PUBLISHED', version = version + 1, published_at = :now, updated_at = :now, updated_by = :actor
                                WHERE revision_id = :id
                                AND version = :version
                                AND status = 'DRAFT'
                                """)
                        .param("id", id)
                        .param("version", version)
                        .param("actor", actor)
                        .param("now", JdbcRows.timestamp(now))
                        .update()
                == 1;
    }

    @Transactional
    public boolean withdraw(long id, long version, long actor, Instant now) {
        return jdbc.sql(
                                """
                                UPDATE gateway_legal_revisions
                                SET status = 'WITHDRAWN', version = version + 1, updated_at = :now, updated_by = :actor
                                WHERE revision_id = :id
                                AND version = :version
                                AND status IN ('DRAFT', 'PUBLISHED')
                                """)
                        .param("id", id)
                        .param("version", version)
                        .param("actor", actor)
                        .param("now", JdbcRows.timestamp(now))
                        .update()
                == 1;
    }

    public Optional<RevisionRow> find(long id) {
        return jdbc.sql("SELECT * FROM gateway_legal_revisions WHERE revision_id = ?")
                .param(id)
                .query(JdbcRows.mapperFor(RevisionRow.class))
                .optional();
    }

    public List<RevisionRow> current() {
        return jdbc.sql(
                        "SELECT * FROM gateway_legal_revisions WHERE status='PUBLISHED' ORDER BY"
                                + " document_type")
                .query(JdbcRows.mapperFor(RevisionRow.class))
                .list();
    }

    public List<RevisionRow> list(int offset, int limit) {
        return jdbc.sql(
                        """
                        SELECT * FROM gateway_legal_revisions
                        ORDER BY updated_at DESC, revision_id DESC
                        LIMIT :limit OFFSET :offset
                        """)
                .param("limit", limit)
                .param("offset", offset)
                .query(JdbcRows.mapperFor(RevisionRow.class))
                .list();
    }
}
