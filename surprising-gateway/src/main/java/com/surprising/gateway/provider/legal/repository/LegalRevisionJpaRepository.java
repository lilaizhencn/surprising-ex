package com.surprising.gateway.provider.legal.repository;

import java.time.Instant;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface LegalRevisionJpaRepository extends JpaRepository<LegalRevisionEntity, Long> {
    @Query(
            value = "SELECT pg_advisory_xact_lock(hashtextextended(:lockKey, 0))",
            nativeQuery = true)
    void lockAdvisory(@Param("lockKey") String lockKey);

    @Query(
            value =
                    "SELECT r.revision_id FROM gateway_legal_revisions r WHERE r.status='PUBLISHED'"
                            + " AND r.document_type IN ('USER_AGREEMENT','PRIVACY_POLICY') AND"
                            + " EXISTS(SELECT 1 FROM gateway_legal_translations t WHERE"
                            + " t.revision_id=r.revision_id AND t.locale='en-US') ORDER BY"
                            + " r.document_type",
            nativeQuery = true)
    List<Long> currentAccountRevisionIds();

    @Query(
            value =
                    "INSERT INTO gateway_legal_revisions(document_type, revision_label, created_by,"
                        + " updated_by, created_at, updated_at) VALUES (:docType, :label, :actor,"
                        + " :actor, :now, :now) RETURNING revision_id",
            nativeQuery = true)
    long insertDraft(
            @Param("docType") String docType,
            @Param("label") String label,
            @Param("actor") long actor,
            @Param("now") Instant now);

    @Modifying
    @Transactional
    @Query(
            value =
                    "UPDATE gateway_legal_revisions SET revision_label = :label, version = version"
                        + " + 1, updated_by = :actor, updated_at = :now WHERE revision_id = :id AND"
                        + " version = :version AND status = 'DRAFT' AND document_type = :docType",
            nativeQuery = true)
    int updateDraft(
            @Param("id") long id,
            @Param("version") long version,
            @Param("docType") String docType,
            @Param("label") String label,
            @Param("actor") long actor,
            @Param("now") Instant now);

    @Modifying
    @Transactional
    @Query(
            value =
                    "UPDATE gateway_legal_revisions SET status = 'SUPERSEDED', version = version +"
                            + " 1, updated_by = :actor, updated_at = :now WHERE document_type ="
                            + " :docType AND status = 'PUBLISHED'",
            nativeQuery = true)
    void supersedeCurrent(
            @Param("docType") String docType,
            @Param("actor") long actor,
            @Param("now") Instant now);

    @Modifying
    @Transactional
    @Query(
            value =
                    "UPDATE gateway_legal_revisions SET status = 'PUBLISHED', version = version +"
                        + " 1, published_at = :now, updated_at = :now, updated_by = :actor WHERE"
                        + " revision_id = :id AND version = :version AND status = 'DRAFT'",
            nativeQuery = true)
    int publish(
            @Param("id") long id,
            @Param("version") long version,
            @Param("actor") long actor,
            @Param("now") Instant now);

    @Modifying
    @Transactional
    @Query(
            value =
                    "UPDATE gateway_legal_revisions SET status = 'WITHDRAWN', version = version +"
                        + " 1, updated_at = :now, updated_by = :actor WHERE revision_id = :id AND"
                        + " version = :version AND status IN ('DRAFT', 'PUBLISHED')",
            nativeQuery = true)
    int withdraw(
            @Param("id") long id,
            @Param("version") long version,
            @Param("actor") long actor,
            @Param("now") Instant now);

    List<LegalRevisionEntity> findByStatusOrderByDocumentTypeAsc(String status);

    @Query(
            value =
                    "SELECT * FROM gateway_legal_revisions ORDER BY updated_at DESC, revision_id"
                            + " DESC LIMIT :limit OFFSET :offset",
            nativeQuery = true)
    List<LegalRevisionEntity> listPage(@Param("limit") int limit, @Param("offset") int offset);
}
