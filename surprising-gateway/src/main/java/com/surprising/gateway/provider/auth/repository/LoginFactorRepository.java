package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.model.LoginVerificationRows.Factor;
import com.surprising.jdbc.JdbcRows;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只访问gateway_login_factors；联系方式更新属于用户表Repository。 */
@Repository
public class LoginFactorRepository {
    private final JdbcClient jdbc;

    public LoginFactorRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<Factor> factors(long userId) {
        return jdbc.sql(
                        "SELECT method, destination, enabled, verified_at, updated_at FROM"
                                + " gateway_login_factors WHERE user_id = ? ORDER BY method")
                .params(userId)
                .query(JdbcRows.mapperFor(Factor.class))
                .list();
    }

    public void saveFactor(
            long userId, String method, String destination, boolean enabled, Instant now) {
        jdbc.sql(
                        """
                        INSERT INTO gateway_login_factors(user_id, method, destination, enabled, verified_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(user_id, method) DO UPDATE
                        SET destination = EXCLUDED.destination, enabled = EXCLUDED.enabled, verified_at = EXCLUDED.verified_at, updated_at = EXCLUDED.updated_at
                        """)
                .params(
                        userId,
                        method,
                        destination,
                        enabled,
                        JdbcRows.timestamp(now),
                        JdbcRows.timestamp(now))
                .update();
    }
}
