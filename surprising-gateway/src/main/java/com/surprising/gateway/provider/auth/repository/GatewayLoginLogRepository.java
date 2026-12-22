package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.AdminCursorPage;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只负责 {@code gateway_login_logs} 表。 */
@Repository
public class GatewayLoginLogRepository {
    private final JdbcClient jdbc;

    public GatewayLoginLogRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public AdminCursorPage.CursorPage<LoginLogResponse> findPage(
            Long userId, String result, CreatedAtPageQuery query) {
        var sort =
                new AdminCursorPage.SortSpec(
                        "createdAt", "created_at", "login_id", query.descending());
        return AuthCursorQueries.query(
                jdbc,
                "SELECT login_id, user_id, result, reason, user_agent, ip_address, created_at FROM"
                        + " gateway_login_logs WHERE (CAST(? AS text) IS NULL OR user_id = ?) AND"
                        + " (CAST(? AS text) IS NULL OR result = ?)",
                sort,
                query.after(),
                query.limit(),
                LoginLogResponse.class,
                LoginLogResponse::createdAt,
                LoginLogResponse::loginId,
                userId,
                userId,
                result,
                result);
    }

    public void append(
            long userId,
            String result,
            String reason,
            String userAgent,
            String ipAddress,
            Instant now) {
        jdbc.sql(
                        "INSERT INTO gateway_login_logs (user_id, result, reason, user_agent,"
                                + " ip_address, created_at) VALUES (?, ?, ?, ?, ?, ?)")
                .params(
                        userId <= 0 ? null : userId,
                        result,
                        reason,
                        userAgent,
                        ipAddress,
                        JdbcRows.timestamp(now))
                .update();
    }

    public List<KnownIp> knownIps(long userId, int limit, int offset) {
        return jdbc.sql(
                        "SELECT ip_address, count(*) AS login_count, max(created_at) AS last_seen"
                            + " FROM gateway_login_logs WHERE user_id = ? AND ip_address IS NOT"
                            + " NULL AND ip_address <> '' GROUP BY ip_address ORDER BY last_seen"
                            + " DESC, ip_address LIMIT ? OFFSET ?")
                .params(userId, limit, offset)
                .query(JdbcRows.mapperFor(KnownIp.class))
                .list();
    }

    public int countSuccessfulLoginsFromIpSince(long userId, String ipAddress, Instant since) {
        Integer count =
                jdbc.sql(
                                "SELECT count(*) FROM gateway_login_logs WHERE user_id = ? AND"
                                    + " result = 'SUCCESS' AND ip_address = ? AND created_at >= ?")
                        .params(userId, ipAddress, JdbcRows.timestamp(since))
                        .query(Integer.class)
                        .single();
        return count != null ? count : 0;
    }

    public record KnownIp(String ipAddress, long loginCount, Instant lastSeen) {}
}
