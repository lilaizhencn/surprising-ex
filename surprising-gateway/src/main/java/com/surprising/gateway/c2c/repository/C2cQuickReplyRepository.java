package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cProfileRows.QuickReply;
import com.surprising.jdbc.JdbcRows;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只访问c2c_quick_replies；用户串行锁与配额由Service持有。 */
@Repository
public class C2cQuickReplyRepository {
    private final JdbcClient jdbc;

    public C2cQuickReplyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<QuickReply> byUser(long userId) {
        return jdbc.sql(
                        "SELECT reply_id AS id, user_id, text FROM c2c_quick_replies WHERE"
                                + " user_id=? ORDER BY created_at, reply_id")
                .params(userId)
                .query(JdbcRows.mapperFor(QuickReply.class))
                .list();
    }

    public Optional<Long> owner(UUID id) {
        return jdbc.sql("SELECT user_id FROM c2c_quick_replies WHERE reply_id=?")
                .params(id)
                .query(Long.class)
                .optional();
    }

    public long count(long userId) {
        return jdbc.sql("SELECT count(*) FROM c2c_quick_replies WHERE user_id=?")
                .params(userId)
                .query(Long.class)
                .single();
    }

    public void save(UUID id, long userId, String text) {
        jdbc.sql(
                        """
                        INSERT INTO c2c_quick_replies(reply_id, user_id, text) VALUES(?, ?, ?)
                        ON CONFLICT(reply_id) DO UPDATE SET text=EXCLUDED.text WHERE c2c_quick_replies.user_id=EXCLUDED.user_id
                        """)
                .params(id, userId, text)
                .update();
    }

    public void delete(long userId, UUID id) {
        jdbc.sql("DELETE FROM c2c_quick_replies WHERE user_id=? AND reply_id=?")
                .params(userId, id)
                .update();
    }
}
