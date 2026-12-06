package com.surprising.gateway.provider.auth.repository;

import com.surprising.jpa.JpaSqlOperations;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Repository;

/** 只负责 {@code gateway_roles} 表。 */
@Repository
public class GatewayRoleRepository {
    private static final String COLS = "role_id, role_code, role_name, created_at";
    private final JpaSqlOperations jdbcTemplate;

    public GatewayRoleRepository(JpaSqlOperations jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void ensure(String roleCode, String roleName, Instant now) {
        jdbcTemplate.update(
                "INSERT INTO gateway_roles (role_code, role_name, created_at) VALUES (?, ?, ?) ON"
                        + " CONFLICT (role_code) DO NOTHING",
                roleCode,
                roleName,
                now);
    }

    public RoleRecord requireByCode(String roleCode) {
        return jdbcTemplate
                .queryOptional(
                        "SELECT " + COLS + " FROM gateway_roles WHERE role_code = ?",
                        RoleRecord.class,
                        roleCode)
                .orElseThrow(() -> new IllegalArgumentException("role not found"));
    }

    public List<RoleRecord> findAll() {
        return jdbcTemplate.query(
                "SELECT " + COLS + " FROM gateway_roles ORDER BY role_code", RoleRecord.class);
    }

    public Map<Long, RoleRecord> findByIds(Collection<Long> roleIds) {
        if (Guards.isEmpty(roleIds)) return Map.of();
        return jdbcTemplate
                .query(
                        "SELECT " + COLS + " FROM gateway_roles WHERE role_id IN (:ids)",
                        Map.of("ids", roleIds),
                        RoleRecord.class)
                .stream()
                .collect(Collectors.toUnmodifiableMap(RoleRecord::roleId, Function.identity()));
    }

    public record RoleRecord(long roleId, String roleCode, String roleName, Instant createdAt) {}
}
