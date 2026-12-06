package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.jpa.JpaSqlOperations;
import com.surprising.trading.api.utils.AdminCursorPage;
import java.util.List;
import org.springframework.stereotype.Repository;

/** 提供合规控制台的用户列表投影。 */
@Repository
public class ComplianceUserProjectionRepository {
    private static final List<AdminCursorPage.SortSpec> SORTS =
            List.of(
                    new AdminCursorPage.SortSpec("updatedAt", "updated_at", "user_id", true),
                    new AdminCursorPage.SortSpec("updatedAt", "updated_at", "user_id", false));
    private static final String BASE_SQL =
            """
            SELECT * FROM (
                SELECT u.user_id, u.username, u.status AS user_status,
                       COALESCE(NULLIF(BTRIM(k.kyc_level), ''), 'NONE') AS kyc_level,
                       COALESCE(NULLIF(BTRIM(k.status), ''), 'UNVERIFIED') AS kyc_status, k.country,
                       COALESCE((SELECT COUNT(*) FROM gateway_user_risk_tags t WHERE t.user_id = u.user_id AND t.status = 'ACTIVE'), 0) AS active_risk_tags,
                       COALESCE((SELECT COUNT(*) FROM gateway_user_aml_cases c WHERE c.user_id = u.user_id AND c.status IN ('OPEN', 'REVIEWING', 'ESCALATED', 'RESTRICTED')), 0) AS open_aml_cases,
                       GREATEST(u.updated_at, COALESCE(k.updated_at, u.updated_at)) AS updated_at
                  FROM gateway_users u LEFT JOIN gateway_user_kyc_profiles k ON k.user_id = u.user_id
                 WHERE (CAST(? AS text) IS NULL OR u.user_id = ?) AND (CAST(? AS text) IS NULL OR k.status = ?)
                   AND (CAST(? AS text) IS NULL OR EXISTS (SELECT 1 FROM gateway_user_risk_tags t WHERE t.user_id = u.user_id AND t.status = 'ACTIVE' AND t.tag_code = ?))
            ) q WHERE TRUE\
            """;
    private final JpaSqlOperations jdbcTemplate;

    public ComplianceUserProjectionRepository(JpaSqlOperations jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public AdminCursorPage.CursorPage<ComplianceUserSummary> usersPage(
            Long userId, String kycStatus, String tagCode, AuthPageQuery pageQuery) {
        return AuthCursorQueries.query(
                jdbcTemplate,
                BASE_SQL,
                AuthCursorQueries.resolveSort(SORTS, pageQuery),
                pageQuery.after(),
                pageQuery.limit(),
                ComplianceUserSummary.class,
                ComplianceUserSummary::updatedAt,
                ComplianceUserSummary::userId,
                userId,
                userId,
                kycStatus,
                kycStatus,
                tagCode,
                tagCode);
    }
}
