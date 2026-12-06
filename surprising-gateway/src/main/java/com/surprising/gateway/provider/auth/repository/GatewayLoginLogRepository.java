package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.jpa.JpaSqlOperations;
import com.surprising.trading.api.utils.AdminCursorPage;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Repository;

/** 只负责 {@code gateway_login_logs} 表。 */
@Repository
public class GatewayLoginLogRepository {
    private final JpaSqlOperations jdbcTemplate;

    public GatewayLoginLogRepository(JpaSqlOperations jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public AdminCursorPage.CursorPage<LoginLogResponse> findPage(
            Long userId, String result, CreatedAtPageQuery query) {
        var sort =
                new AdminCursorPage.SortSpec(
                        "createdAt", "created_at", "login_id", query.descending());
        return AuthCursorQueries.query(
                jdbcTemplate,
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
        jdbcTemplate.update(
                "INSERT INTO gateway_login_logs (user_id, result, reason, user_agent, ip_address,"
                        + " created_at) VALUES (?, ?, ?, ?, ?, ?)",
                userId <= 0 ? null : userId,
                result,
                reason,
                userAgent,
                ipAddress,
                now);
    }

    public List<KnownIp> knownIps(long userId, int limit, int offset) {
        return jdbcTemplate.query(
                "SELECT ip_address, count(*) AS login_count, max(created_at) AS last_seen FROM"
                    + " gateway_login_logs WHERE user_id = ? AND ip_address IS NOT NULL AND"
                    + " ip_address <> '' GROUP BY ip_address ORDER BY last_seen DESC, ip_address"
                    + " LIMIT ? OFFSET ?",
                KnownIp.class,
                userId,
                limit,
                offset);
    }

    public int countSuccessfulLoginsFromIpSince(long userId, String ipAddress, Instant since) {
        Integer count =
                jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM gateway_login_logs WHERE user_id = ? AND result ="
                                + " 'SUCCESS' AND ip_address = ? AND created_at >= ?",
                        Integer.class,
                        userId,
                        ipAddress,
                        since);
        return count != null ? count : 0;
    }

    public record KnownIp(String ipAddress, long loginCount, Instant lastSeen) {}
}
