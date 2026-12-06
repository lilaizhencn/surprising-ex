package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cProfileRows.QuickReply;
import com.surprising.jpa.JpaSqlOperations;
import java.util.*;
import org.springframework.stereotype.Repository;

/** 只访问c2c_quick_replies；用户串行锁与配额由Service持有。 */
@Repository
public class C2cQuickReplyRepository {
    private final JpaSqlOperations jdbc;

    public C2cQuickReplyRepository(JpaSqlOperations jdbc) {
        this.jdbc = jdbc;
    }

    public List<QuickReply> byUser(long userId) {
        return jdbc.query(
                "SELECT reply_id AS id, user_id, text FROM c2c_quick_replies WHERE user_id=? ORDER"
                        + " BY created_at, reply_id",
                QuickReply.class,
                userId);
    }

    public Optional<Long> owner(UUID id) {
        return jdbc.queryOptional(
                "SELECT user_id FROM c2c_quick_replies WHERE reply_id=?", Long.class, id);
    }

    public long count(long userId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM c2c_quick_replies WHERE user_id=?", Long.class, userId);
    }

    public void save(UUID id, long userId, String text) {
        jdbc.update(
                """
                INSERT INTO c2c_quick_replies(reply_id, user_id, text) VALUES(?, ?, ?)
                ON CONFLICT(reply_id) DO UPDATE SET text=EXCLUDED.text WHERE c2c_quick_replies.user_id=EXCLUDED.user_id
                """,
                id,
                userId,
                text);
    }

    public void delete(long userId, UUID id) {
        jdbc.update("DELETE FROM c2c_quick_replies WHERE user_id=? AND reply_id=?", userId, id);
    }
}
