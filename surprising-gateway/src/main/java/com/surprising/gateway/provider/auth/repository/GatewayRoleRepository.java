package com.surprising.gateway.provider.auth.repository;

import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只负责 {@code gateway_roles} 表。 */
@Repository
public class GatewayRoleRepository {
    private static final String COLS = "role_id, role_code, role_name, created_at";
    private final JdbcClient jdbc;

    public GatewayRoleRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void ensure(String roleCode, String roleName, Instant now) {
        jdbc.sql(
                        "INSERT INTO gateway_roles (role_code, role_name, created_at) VALUES (?, ?,"
                                + " ?) ON CONFLICT (role_code) DO NOTHING")
                .params(roleCode, roleName, JdbcRows.timestamp(now))
                .update();
    }

    public RoleRecord requireByCode(String roleCode) {
        return jdbc.sql("SELECT " + COLS + " FROM gateway_roles WHERE role_code = ?")
                .params(roleCode)
                .query(JdbcRows.mapperFor(RoleRecord.class))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("role not found"));
    }

    public List<RoleRecord> findAll() {
        return jdbc.sql("SELECT " + COLS + " FROM gateway_roles ORDER BY role_code")
                .query(JdbcRows.mapperFor(RoleRecord.class))
                .list();
    }

    public Map<Long, RoleRecord> findByIds(Collection<Long> roleIds) {
        if (Guards.isEmpty(roleIds)) return Map.of();
        return jdbc
                .sql("SELECT " + COLS + " FROM gateway_roles WHERE role_id IN (:ids)")
                .param("ids", roleIds)
                .query(JdbcRows.mapperFor(RoleRecord.class))
                .list()
                .stream()
                .collect(Collectors.toUnmodifiableMap(RoleRecord::roleId, Function.identity()));
    }

    public record RoleRecord(long roleId, String roleCode, String roleName, Instant createdAt) {}
}
