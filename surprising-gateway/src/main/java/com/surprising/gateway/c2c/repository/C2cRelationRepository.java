package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cProfileRows.Relation;
import com.surprising.jdbc.JdbcRows;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只写c2c_relations；本人列表的只读关联用途见对应方法。 */
@Repository
public class C2cRelationRepository {
    private final JdbcClient jdbc;

    public C2cRelationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean blockedEitherDirection(long userId, long otherUserId) {
        return Boolean.TRUE.equals(
                jdbc.sql(
                                "SELECT EXISTS(SELECT 1 FROM c2c_relations WHERE kind='BLOCK' AND"
                                        + " ((user_id=? AND target_user_id=?) OR (user_id=? AND"
                                        + " target_user_id=?)))")
                        .params(userId, otherUserId, otherUserId, userId)
                        .query(Boolean.class)
                        .single());
    }

    /** 本人关系为稳定分页根；档案昵称和唯一商家状态仅补充显示，不扩大关系行数。 */
    public List<Relation> byUser(long userId, String kind, int count, int offset) {
        return jdbc.sql(
                        """
                        SELECT r.target_user_id, r.kind, COALESCE(p.nickname,'用户'||right(r.target_user_id::text,6)) AS nickname,
                            c.status AS merchant_status, c.tier
                        FROM c2c_relations r LEFT JOIN c2c_profiles p ON p.user_id=r.target_user_id
                        LEFT JOIN c2c_merchants c ON c.user_id=r.target_user_id WHERE r.user_id=? AND r.kind=?
                        ORDER BY r.created_at DESC, r.target_user_id DESC LIMIT ? OFFSET ?
                        """)
                .params(userId, kind, count, offset)
                .query(JdbcRows.mapperFor(Relation.class))
                .list();
    }

    public void insert(long userId, long target, String kind) {
        jdbc.sql(
                        "INSERT INTO c2c_relations(user_id, target_user_id, kind) VALUES(?, ?, ?)"
                                + " ON CONFLICT DO NOTHING")
                .params(userId, target, kind)
                .update();
    }

    public void delete(long userId, long target, String kind) {
        jdbc.sql("DELETE FROM c2c_relations WHERE user_id=? AND target_user_id=? AND kind=?")
                .params(userId, target, kind)
                .update();
    }

    public boolean follows(long user, long target) {
        return Boolean.TRUE.equals(
                jdbc.sql(
                                "SELECT EXISTS(SELECT 1 FROM c2c_relations WHERE user_id=? AND"
                                        + " target_user_id=? AND kind='FOLLOW')")
                        .params(user, target)
                        .query(Boolean.class)
                        .single());
    }
}
