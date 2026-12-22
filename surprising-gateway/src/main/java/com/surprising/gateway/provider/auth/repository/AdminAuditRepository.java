package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.*;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只负责 {@code gateway_admin_operation_logs} 表。 */
@Repository
@Slf4j
public class AdminAuditRepository {
    private static final String BASE_SQL =
            "SELECT operation_id, admin_user_id, admin_username, admin_roles, service, http_method,"
                + " request_path, query_string, target_uri, request_body_sha256, response_status,"
                + " duration_ms, success, error_message, user_agent, ip_address, created_at FROM"
                + " gateway_admin_operation_logs WHERE (CAST(? AS text) IS NULL OR admin_user_id ="
                + " ?) AND (CAST(? AS text) IS NULL OR service = ?) AND (CAST(? AS text) IS NULL OR"
                + " http_method = ?) AND (CAST(? AS text) IS NULL OR success = ?)";
    private final JdbcClient jdbc;

    public AdminAuditRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void record(AdminOperationRecord record) {
        try {
            recordRequired(record);
        } catch (DataAccessException ex) {
            log.warn(
                    "admin operation audit write failed service={} method={} path={}",
                    record.service(),
                    record.httpMethod(),
                    record.requestPath(),
                    ex);
        }
    }

    /** Internal financial operations must record intent before issuing a Core command. */
    public void recordRequired(AdminOperationRecord record) {
        jdbc.sql(
                        "INSERT INTO gateway_admin_operation_logs (admin_user_id, admin_username,"
                            + " admin_roles, service, http_method, request_path, query_string,"
                            + " target_uri, request_body_sha256, response_status, duration_ms,"
                            + " success, error_message, user_agent, ip_address, created_at) VALUES"
                            + " (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
                .params(
                        record.adminUserId(),
                        record.adminUsername(),
                        record.adminRoles() == null ? null : String.join(",", record.adminRoles()),
                        normalizeService(record.service()),
                        normalizeMethod(record.httpMethod()),
                        truncate(record.requestPath(), 2048),
                        truncate(record.queryString(), 2048),
                        truncate(record.targetUri(), 4096),
                        record.requestBodySha256(),
                        record.responseStatus(),
                        record.durationMs(),
                        record.success(),
                        truncate(record.errorMessage(), 1024),
                        truncate(record.userAgent(), 512),
                        truncate(record.ipAddress(), 128),
                        JdbcRows.timestamp(
                                record.createdAt() == null ? Instant.now() : record.createdAt()))
                .update();
    }

    public AdminCursorPage.CursorPage<AdminOperationLogResponse> operationLogPage(
            Long adminUserId,
            String service,
            String method,
            Boolean success,
            CreatedAtPageQuery query) {
        var sort =
                new AdminCursorPage.SortSpec(
                        "createdAt", "created_at", "operation_id", query.descending());
        return AuthCursorQueries.query(
                jdbc,
                BASE_SQL,
                sort,
                query.after(),
                query.limit(),
                this::toResponse,
                AdminOperationLogResponse::createdAt,
                AdminOperationLogResponse::operationId,
                adminUserId,
                adminUserId,
                service,
                service,
                method,
                method,
                success,
                success);
    }

    private AdminOperationLogResponse toResponse(ResultSet rs, int rowNum) throws SQLException {
        return new AdminOperationLogResponse(
                rs.getLong("operation_id"),
                JdbcRows.getNullableLong(rs, "admin_user_id"),
                rs.getString("admin_username"),
                splitRoles(rs.getString("admin_roles")),
                rs.getString("service"),
                rs.getString("http_method"),
                rs.getString("request_path"),
                rs.getString("query_string"),
                rs.getString("target_uri"),
                rs.getString("request_body_sha256"),
                JdbcRows.getNullableInt(rs, "response_status"),
                JdbcRows.getNullableLong(rs, "duration_ms"),
                rs.getBoolean("success"),
                rs.getString("error_message"),
                rs.getString("user_agent"),
                rs.getString("ip_address"),
                JdbcRows.toInstant(rs, "created_at"));
    }

    private static List<String> splitRoles(String roles) {
        return Guards.isBlank(roles)
                ? List.of()
                : Arrays.stream(roles.split(","))
                        .map(String::trim)
                        .filter(s -> !s.isBlank())
                        .toList();
    }

    private static String normalizeService(String service) {
        String s = Guards.isBlank(service) ? null : service.trim().toLowerCase(Locale.ROOT);
        return s == null || !s.matches("[a-z0-9][a-z0-9_-]{0,63}") ? "unknown" : s;
    }

    private static String normalizeMethod(String method) {
        String m = Guards.isBlank(method) ? null : method.trim().toUpperCase(Locale.ROOT);
        return m == null || !m.matches("[A-Z]{3,16}") ? "GET" : m;
    }

    private static String truncate(String value, int maxLength) {
        return value == null || value.length() <= maxLength ? value : value.substring(0, maxLength);
    }
}
