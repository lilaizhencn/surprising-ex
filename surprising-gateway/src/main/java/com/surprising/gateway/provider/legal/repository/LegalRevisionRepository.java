package com.surprising.gateway.provider.legal.repository;

import com.surprising.gateway.provider.legal.model.LegalDocumentType;
import com.surprising.gateway.provider.legal.model.LegalModels.Content;
import com.surprising.gateway.provider.legal.model.LegalModels.RevisionRow;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Repository;

/** Only writes gateway_legal_revisions. Publication is serialized per document type. */
@Repository
public class LegalRevisionRepository {
    private final LegalRevisionJpaRepository jpa;

    public LegalRevisionRepository(LegalRevisionJpaRepository jpa) {
        this.jpa = jpa;
    }

    public void lockType(LegalDocumentType type) {
        jpa.lockAdvisory("surprising/legal/" + type.name());
    }

    public List<Long> currentAccountRevisionIds() {
        return jpa.currentAccountRevisionIds();
    }

    public long create(Content content, long actor, Instant now) {
        return jpa.insertDraft(content.type().name(), content.revisionLabel(), actor, now);
    }

    public boolean update(long id, long version, Content content, long actor, Instant now) {
        return jpa.updateDraft(id, version, content.type().name(), content.revisionLabel(), actor, now) == 1;
    }

    public void supersedeCurrent(LegalDocumentType type, long actor, Instant now) {
        jpa.supersedeCurrent(type.name(), actor, now);
    }

    public boolean publish(long id, long version, long actor, Instant now) {
        return jpa.publish(id, version, actor, now) == 1;
    }

    public boolean withdraw(long id, long version, long actor, Instant now) {
        return jpa.withdraw(id, version, actor, now) == 1;
    }

    public Optional<RevisionRow> find(long id) {
        return jpa.findById(id).map(LegalRevisionEntity::toRow);
    }

    public List<RevisionRow> current() {
        return jpa.findByStatusOrderByDocumentTypeAsc("PUBLISHED").stream().map(LegalRevisionEntity::toRow).toList();
    }

    public List<RevisionRow> list(int offset, int limit) {
        return jpa.listPage(limit, offset).stream().map(LegalRevisionEntity::toRow).toList();
    }
}
