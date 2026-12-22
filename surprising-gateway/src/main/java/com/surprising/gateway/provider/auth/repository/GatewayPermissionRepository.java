package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.model.AuthModels.AdminPermissionResponse;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.Guards;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只负责 {@code gateway_permissions} 表。 */
@Repository
public class GatewayPermissionRepository {
    private final JdbcClient jdbc;

    public GatewayPermissionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<AdminPermissionResponse> findAllResponses() {
        return jdbc.sql(
                        "SELECT permission_code, permission_name, description, created_at FROM"
                                + " gateway_permissions ORDER BY permission_code")
                .query(JdbcRows.mapperFor(AdminPermissionResponse.class))
                .list();
    }

    public Map<String, PermissionRecord> findByCodes(Collection<String> permissionCodes) {
        if (Guards.isEmpty(permissionCodes)) return Map.of();
        return jdbc
                .sql(
                        "SELECT permission_id, permission_code FROM gateway_permissions WHERE"
                                + " permission_code IN (:codes)")
                .param("codes", permissionCodes)
                .query(JdbcRows.mapperFor(PermissionRecord.class))
                .list()
                .stream()
                .collect(
                        Collectors.toUnmodifiableMap(
                                PermissionRecord::permissionCode, Function.identity()));
    }

    public Map<Long, PermissionRecord> findByIds(Collection<Long> permissionIds) {
        if (Guards.isEmpty(permissionIds)) return Map.of();
        return jdbc
                .sql(
                        "SELECT permission_id, permission_code FROM gateway_permissions WHERE"
                                + " permission_id IN (:ids)")
                .param("ids", permissionIds)
                .query(JdbcRows.mapperFor(PermissionRecord.class))
                .list()
                .stream()
                .collect(
                        Collectors.toUnmodifiableMap(
                                PermissionRecord::permissionId, Function.identity()));
    }

    public record PermissionRecord(long permissionId, String permissionCode) {}
}
