package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cChatRows.Activity;
import com.surprising.gateway.c2c.model.C2cModels.C2cMessage;
import com.surprising.jdbc.JdbcRows;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只访问c2c_messages；发送权限、配额阈值及原请求匹配由Service聚合。 */
@Repository
public class C2cMessageRepository {
    private static final String SELECT =
            "SELECT message_id, conversation_id, sender_user_id, request_id, text, attachment_id,"
                    + " author_kind, created_at FROM c2c_messages";
    private final JdbcClient jdbc;

    public C2cMessageRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<C2cMessage> byRequest(UUID conversation, UUID request) {
        return jdbc.sql(SELECT + " WHERE conversation_id=? AND request_id=?")
                .params(conversation, request)
                .query(JdbcRows.mapperFor(C2cMessage.class))
                .optional();
    }

    public void insert(
            UUID conversation, long user, UUID request, String text, UUID attachment, String kind) {
        jdbc.sql(
                        "INSERT INTO c2c_messages(conversation_id, sender_user_id, request_id,"
                                + " text, attachment_id, author_kind) VALUES(?, ?, ?, ?, ?, ?)")
                .params(conversation, user, request, text, attachment, kind)
                .update();
    }

    public Activity activity(long userId) {
        return jdbc.sql(
                        "SELECT count(*) FILTER(WHERE created_at>now()-interval '1 minute') AS"
                            + " minute, count(*) AS day FROM c2c_messages WHERE sender_user_id=?"
                            + " AND created_at>now()-interval '24 hours'")
                .params(userId)
                .query(JdbcRows.mapperFor(Activity.class))
                .single();
    }

    public List<C2cMessage> page(
            UUID conversation, long boundary, boolean older, boolean latest, int count) {
        return jdbc.sql(
                        SELECT
                                + " WHERE conversation_id=? AND message_id "
                                + (latest ? "<=" : older ? "<" : ">")
                                + " ? ORDER BY message_id "
                                + (older ? "DESC" : "ASC")
                                + " LIMIT ?")
                .params(conversation, boundary, count)
                .query(JdbcRows.mapperFor(C2cMessage.class))
                .list();
    }

    public boolean exists(UUID conversation, long id) {
        return Boolean.TRUE.equals(
                jdbc.sql(
                                "SELECT EXISTS(SELECT 1 FROM c2c_messages WHERE conversation_id=?"
                                        + " AND message_id=?)")
                        .params(conversation, id)
                        .query(Boolean.class)
                        .single());
    }

    public boolean referencesAttachment(UUID id) {
        return Boolean.TRUE.equals(
                jdbc.sql("SELECT EXISTS(SELECT 1 FROM c2c_messages WHERE attachment_id=?)")
                        .params(id)
                        .query(Boolean.class)
                        .single());
    }
}
