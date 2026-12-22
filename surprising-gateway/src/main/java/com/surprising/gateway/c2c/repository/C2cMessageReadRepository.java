package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cModels.C2cReadPosition;
import com.surprising.jdbc.JdbcRows;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只访问c2c_message_reads；以数据库GREATEST保证已读水位单调，归属及游标有效性由Service验证。 */
@Repository
public class C2cMessageReadRepository {
    private final JdbcClient jdbc;

    public C2cMessageReadRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void ensureParticipants(UUID id, long low, long high) {
        jdbc.sql(
                        "INSERT INTO c2c_message_reads(conversation_id, user_id) VALUES(?, ?), (?,"
                                + " ?) ON CONFLICT DO NOTHING")
                .params(id, low, id, high)
                .update();
    }

    public List<C2cReadPosition> forConversation(UUID id) {
        return jdbc.sql(
                        "SELECT user_id, last_message_id AS message_id, last_event_id AS event_id,"
                            + " revision FROM c2c_message_reads WHERE conversation_id=? ORDER BY"
                            + " user_id")
                .params(id)
                .query(JdbcRows.mapperFor(C2cReadPosition.class))
                .list();
    }

    public void advance(UUID id, long user, long message, long event) {
        jdbc.sql(
                        """
                        INSERT INTO c2c_message_reads(conversation_id, user_id, last_message_id, last_event_id, revision)
                        VALUES(?, ?, ?, ?, 1) ON CONFLICT(conversation_id, user_id) DO UPDATE SET
                            last_message_id=GREATEST(c2c_message_reads.last_message_id, EXCLUDED.last_message_id),
                            last_event_id=GREATEST(c2c_message_reads.last_event_id, EXCLUDED.last_event_id), revision=c2c_message_reads.revision+1
                            WHERE c2c_message_reads.last_message_id<EXCLUDED.last_message_id OR c2c_message_reads.last_event_id<EXCLUDED.last_event_id
                        """)
                .params(id, user, message, event)
                .update();
    }
}
