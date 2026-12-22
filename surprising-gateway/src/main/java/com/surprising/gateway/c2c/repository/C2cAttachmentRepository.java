package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cChatRows.UploadUsage;
import com.surprising.gateway.c2c.model.C2cModels.C2cAttachment;
import com.surprising.jdbc.JdbcRows;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只访问 c2c_attachments；对象存储IO和授权由Service负责。 */
@Repository
public class C2cAttachmentRepository {
    private static final String SELECT =
            "SELECT attachment_id, user_id, order_id, conversation_id, purpose, storage_key,"
                + " content_type, byte_count, sha256, original_name, status FROM c2c_attachments";
    private final JdbcClient jdbc;

    public C2cAttachmentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean readyProof(UUID attachmentId, long owner, UUID orderId) {
        return Boolean.TRUE.equals(
                jdbc.sql(
                                "SELECT EXISTS(SELECT 1 FROM c2c_attachments WHERE attachment_id=?"
                                        + " AND user_id=? AND order_id=? AND purpose='PROOF' AND"
                                        + " status='READY')")
                        .params(attachmentId, owner, orderId)
                        .query(Boolean.class)
                        .single());
    }

    public boolean readyPaymentQr(UUID attachmentId, long owner) {
        return Boolean.TRUE.equals(
                jdbc.sql(
                                "SELECT EXISTS(SELECT 1 FROM c2c_attachments WHERE attachment_id=?"
                                    + " AND user_id=? AND purpose='PAYMENT_QR' AND status='READY')")
                        .params(attachmentId, owner)
                        .query(Boolean.class)
                        .single());
    }

    public Optional<C2cAttachment> find(UUID id) {
        return jdbc.sql(SELECT + " WHERE attachment_id=?")
                .params(id)
                .query(JdbcRows.mapperFor(C2cAttachment.class))
                .optional();
    }

    public List<C2cAttachment> readyByIds(Collection<UUID> ids) {
        var distinct = ids.stream().distinct().toList();
        if (distinct.isEmpty()) return List.of();
        return jdbc.sql(SELECT + " WHERE status='READY' AND attachment_id IN (:ids)")
                .param("ids", distinct)
                .query(JdbcRows.mapperFor(C2cAttachment.class))
                .list();
    }

    public void markReady(UUID id) {
        jdbc.sql(
                        "UPDATE c2c_attachments SET status='READY' WHERE attachment_id=? AND"
                                + " status='UPLOADING'")
                .params(id)
                .update();
    }

    public UploadUsage usage(long user) {
        return jdbc.sql(
                        "SELECT count(*) AS files, COALESCE(sum(byte_count), 0) AS bytes FROM"
                            + " c2c_attachments WHERE user_id=? AND created_at>now()-interval '24"
                            + " hours'")
                .params(user)
                .query(JdbcRows.mapperFor(UploadUsage.class))
                .single();
    }

    public void insert(
            UUID id,
            long user,
            UUID order,
            UUID conversation,
            String purpose,
            String key,
            String mime,
            int bytes,
            String hash,
            String name) {
        jdbc.sql(
                        """
                        INSERT INTO c2c_attachments(attachment_id, user_id, order_id, conversation_id, purpose, storage_key, content_type, byte_count, sha256, original_name)
                        VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)
                .params(id, user, order, conversation, purpose, key, mime, bytes, hash, name)
                .update();
    }
}
