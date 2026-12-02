package com.surprising.gateway.provider.legal.repository;

import com.surprising.gateway.provider.legal.model.LegalDocumentType;
import com.surprising.gateway.provider.legal.model.LegalModels.RevisionRow;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "gateway_legal_revisions")
@Getter
@Setter
@NoArgsConstructor
public class LegalRevisionEntity {
    @Id
    @Column(name = "revision_id")
    private long revisionId;
    @Enumerated(EnumType.STRING)
    @Column(name = "document_type")
    private LegalDocumentType documentType;
    @Column(name = "revision_label")
    private String revisionLabel;
    @Column(name = "status")
    private String status;
    @Column(name = "version")
    private long version;
    @Column(name = "created_by")
    private long createdBy;
    @Column(name = "updated_by")
    private long updatedBy;
    @Column(name = "created_at")
    private Instant createdAt;
    @Column(name = "updated_at")
    private Instant updatedAt;
    @Column(name = "published_at")
    private Instant publishedAt;

    RevisionRow toRow() {
        return new RevisionRow(revisionId, documentType, revisionLabel, status, version,
                createdBy, updatedBy, createdAt, updatedAt, publishedAt);
    }
}
