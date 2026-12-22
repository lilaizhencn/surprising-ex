package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.model.AuthModels.KycDocument;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class KycDocumentRepository {
    private static final String COLS =
            "document_id, user_id, document_type, original_filename, content_type, file_size,"
                    + " sha256, status, created_at, deleted_at";
    private final JdbcClient jdbc;

    public KycDocumentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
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
        return jdbc.sql(
                        """
                        INSERT INTO gateway_user_kyc_documents (user_id, document_type, original_filename, content_type, file_size, sha256, object_key, status, created_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, 'UPLOADED', ?) RETURNING\
                        """
                                + " "
                                + COLS)
                .params(
                        userId,
                        documentType,
                        originalFilename,
                        contentType,
                        fileSize,
                        sha256,
                        objectKey,
                        JdbcRows.timestamp(now))
                .query(JdbcRows.mapperFor(KycDocument.class))
                .single();
    }

    public List<KycDocument> findForUser(long userId) {
        return jdbc.sql(
                        "SELECT "
                                + COLS
                                + " FROM gateway_user_kyc_documents WHERE user_id = ? AND status <>"
                                + " 'DELETED' ORDER BY created_at DESC, document_id DESC")
                .params(userId)
                .query(JdbcRows.mapperFor(KycDocument.class))
                .list();
    }

    public KycDocument findForUser(long userId, long documentId) {
        return jdbc.sql(
                        "SELECT "
                                + COLS
                                + " FROM gateway_user_kyc_documents WHERE user_id = ? AND"
                                + " document_id = ? AND status <> 'DELETED'")
                .params(userId, documentId)
                .query(JdbcRows.mapperFor(KycDocument.class))
                .optional()
                .orElse(null);
    }

    public KycDocument findForAdmin(long userId, long documentId) {
        return findForUser(userId, documentId);
    }

    public String objectKey(long userId, long documentId) {
        return jdbc.sql(
                        "SELECT object_key FROM gateway_user_kyc_documents WHERE user_id = ? AND"
                                + " document_id = ? AND status <> 'DELETED'")
                .params(userId, documentId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("KYC document not found"));
    }

    public List<KycDocument> findOwnedForSubmission(long userId, List<Long> documentIds) {
        List<Long> ids = normalizedIds(documentIds);
        if (ids.isEmpty()) return List.of();
        return jdbc.sql(
                        "SELECT "
                                + COLS
                                + " FROM gateway_user_kyc_documents WHERE user_id = :userId AND"
                                + " document_id IN (:ids) AND status IN ('UPLOADED', 'SUBMITTED')"
                                + " ORDER BY document_id")
                .params(Map.of("userId", userId, "ids", ids))
                .query(JdbcRows.mapperFor(KycDocument.class))
                .list();
    }

    public int markSubmitted(long userId, List<Long> documentIds) {
        List<Long> ids = normalizedIds(documentIds);
        if (ids.isEmpty()) return 0;
        return jdbc.sql(
                        "UPDATE gateway_user_kyc_documents SET status = 'SUBMITTED' WHERE user_id ="
                                + " :userId AND document_id IN (:ids) AND status IN ('UPLOADED',"
                                + " 'SUBMITTED')")
                .params(Map.of("userId", userId, "ids", ids))
                .update();
    }

    public int deleteDraft(long userId, long documentId) {
        return jdbc.sql(
                        "UPDATE gateway_user_kyc_documents SET status = 'DELETED', deleted_at ="
                                + " now() WHERE user_id = ? AND document_id = ? AND status ="
                                + " 'UPLOADED'")
                .params(userId, documentId)
                .update();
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
