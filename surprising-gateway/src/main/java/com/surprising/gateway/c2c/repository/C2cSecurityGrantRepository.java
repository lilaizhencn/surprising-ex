package com.surprising.gateway.c2c.repository;

import com.surprising.jdbc.JdbcRows;
import java.time.Instant;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只访问 c2c_security_grants；凭据绑定用户与原登录令牌摘要，不保存令牌或验证码。 */
@Repository
public class C2cSecurityGrantRepository {
    private final JdbcClient jdbc;

    public C2cSecurityGrantRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public int deleteExpired(int limit) {
        return jdbc.sql(
                        """
                        DELETE FROM c2c_security_grants WHERE (user_id, token_hash) IN (
                            SELECT user_id, token_hash FROM c2c_security_grants WHERE expires_at<now()
                            ORDER BY expires_at LIMIT ? FOR UPDATE SKIP LOCKED)
                        """)
                .params(limit)
                .update();
    }

    public boolean active(long userId, String tokenHash) {
        return Boolean.TRUE.equals(
                jdbc.sql(
                                "SELECT EXISTS(SELECT 1 FROM c2c_security_grants WHERE user_id=?"
                                        + " AND token_hash=? AND expires_at>now())")
                        .params(userId, tokenHash)
                        .query(Boolean.class)
                        .single());
    }

    public void save(long userId, String tokenHash, Instant expiresAt) {
        jdbc.sql(
                        "INSERT INTO c2c_security_grants(user_id, token_hash, expires_at) VALUES"
                                + " (?, ?, ?) ON CONFLICT(user_id, token_hash) DO UPDATE SET"
                                + " expires_at=EXCLUDED.expires_at")
                .params(userId, tokenHash, JdbcRows.timestamp(expiresAt))
                .update();
    }

    public void deleteByUser(long userId) {
        jdbc.sql("DELETE FROM c2c_security_grants WHERE user_id=?").params(userId).update();
    }
}
