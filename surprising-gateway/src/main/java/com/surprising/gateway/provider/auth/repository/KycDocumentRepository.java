package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.model.AuthModels.KycDocument;
import com.surprising.jpa.JpaSqlOperations;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Repository;

@Repository
public class KycDocumentRepository {
    private static final String COLS =
            "document_id, user_id, document_type, original_filename, content_type, file_size,"
                    + " sha256, status, created_at, deleted_at";
    private final JpaSqlOperations jdbcTemplate;

    public KycDocumentRepository(JpaSqlOperations jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public KycDocument insert(
            long userId,
            String documentType,
            String originalFilename,
            String contentType,
            long fileSize,
            String sha256,
            String objectKey,
            Instant now) {
        return jdbcTemplate.queryForObject(
                """
                INSERT INTO gateway_user_kyc_documents (user_id, document_type, original_filename, content_type, file_size, sha256, object_key, status, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UPLOADED', ?) RETURNING\
                """
                        + " "
                        + COLS,
                KycDocument.class,
                userId,
                documentType,
                originalFilename,
                contentType,
                fileSize,
                sha256,
                objectKey,
                now);
    }

    public List<KycDocument> findForUser(long userId) {
        return jdbcTemplate.query(
                "SELECT "
                        + COLS
                        + " FROM gateway_user_kyc_documents WHERE user_id = ? AND status <>"
                        + " 'DELETED' ORDER BY created_at DESC, document_id DESC",
                KycDocument.class,
                userId);
    }

    public KycDocument findForUser(long userId, long documentId) {
        return jdbcTemplate
                .queryOptional(
                        "SELECT "
                                + COLS
                                + " FROM gateway_user_kyc_documents WHERE user_id = ? AND"
                                + " document_id = ? AND status <> 'DELETED'",
                        KycDocument.class,
                        userId,
                        documentId)
                .orElse(null);
    }

    public KycDocument findForAdmin(long userId, long documentId) {
        return findForUser(userId, documentId);
    }

    public String objectKey(long userId, long documentId) {
        return jdbcTemplate
                .queryOptional(
                        "SELECT object_key FROM gateway_user_kyc_documents WHERE user_id = ? AND"
                                + " document_id = ? AND status <> 'DELETED'",
                        String.class,
                        userId,
                        documentId)
                .orElseThrow(() -> new IllegalArgumentException("KYC document not found"));
    }

    public List<KycDocument> findOwnedForSubmission(long userId, List<Long> documentIds) {
        List<Long> ids = normalizedIds(documentIds);
        if (ids.isEmpty()) return List.of();
        return jdbcTemplate.query(
                "SELECT "
                        + COLS
                        + " FROM gateway_user_kyc_documents WHERE user_id = :userId AND document_id"
                        + " IN (:ids) AND status IN ('UPLOADED', 'SUBMITTED') ORDER BY document_id",
                Map.of("userId", userId, "ids", ids),
                KycDocument.class);
    }

    public int markSubmitted(long userId, List<Long> documentIds) {
        List<Long> ids = normalizedIds(documentIds);
        if (ids.isEmpty()) return 0;
        return jdbcTemplate.update(
                "UPDATE gateway_user_kyc_documents SET status = 'SUBMITTED' WHERE user_id = :userId"
                        + " AND document_id IN (:ids) AND status IN ('UPLOADED', 'SUBMITTED')",
                Map.of("userId", userId, "ids", ids));
    }

    public int deleteDraft(long userId, long documentId) {
        return jdbcTemplate.update(
                "UPDATE gateway_user_kyc_documents SET status = 'DELETED', deleted_at = now() WHERE"
                        + " user_id = ? AND document_id = ? AND status = 'UPLOADED'",
                userId,
                documentId);
    }

    private static List<Long> normalizedIds(List<Long> documentIds) {
        if (Guards.isEmpty(documentIds)) return List.of();
        Guards.rejectIf(documentIds.size() > 10, "at most 10 KYC documents may be submitted");
        List<Long> ids =
                documentIds.stream()
                        .map(id -> {
                            Guards.rejectIf(
                                    id == null || id <= 0, "KYC document id must be positive");
                            return id;
                        })
                        .distinct()
                        .toList();
        Guards.rejectIf(ids.size() != documentIds.size(), "KYC document ids must be unique");
        return ids;
    }
}
