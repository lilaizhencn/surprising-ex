package com.surprising.gateway.provider.subaccount.repository;

import com.surprising.gateway.provider.subaccount.model.SubAccountModels.SubAccountRecord;
import com.surprising.jpa.JpaSqlOperations;
import com.surprising.trading.api.utils.Guards;
import java.util.*;
import org.springframework.stereotype.Repository;

@Repository
public class SubAccountRepository {
    private static final String SELECT_SQL =
            "SELECT id, parent_user_id, sub_user_id, sub_account_name, permissions, status,"
                    + " created_at FROM gateway_sub_account_relations";
    private final JpaSqlOperations jdbc;

    public SubAccountRepository(JpaSqlOperations jdbc) {
        this.jdbc = jdbc;
    }

    public SubAccountRecord createRelation(
            long parentUserId, long subUserId, String subAccountName, String permissions) {
        return jdbc.queryForObject(
                """
                INSERT INTO gateway_sub_account_relations(parent_user_id, sub_user_id, sub_account_name, permissions, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'ACTIVE', now(), now())
                RETURNING id, parent_user_id, sub_user_id, sub_account_name, permissions, status, created_at\
                """,
                SubAccountRecord.class,
                parentUserId,
                subUserId,
                subAccountName,
                permissions);
    }

    public List<SubAccountRecord> listByParent(long parentUserId) {
        return jdbc.query(
                SELECT_SQL + " WHERE parent_user_id = ? ORDER BY created_at DESC",
                SubAccountRecord.class,
                parentUserId);
    }

    public List<SubAccountRecord> listForAdmin(Long parentUserId, String status, int limit) {
        var sql = new StringBuilder(SELECT_SQL).append(" WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (parentUserId != null) {
            sql.append(" AND parent_user_id = ?");
            params.add(parentUserId);
        }
        if (Guards.hasText(status)) {
            sql.append(" AND status = ?");
            params.add(status);
        }
        sql.append(" ORDER BY created_at DESC LIMIT ?");
        params.add(Math.clamp(limit, 1, 500));
        return jdbc.query(sql.toString(), SubAccountRecord.class, params.toArray());
    }

    public Optional<SubAccountRecord> findRelation(long parentUserId, long subUserId) {
        return jdbc.queryOptional(
                SELECT_SQL + " WHERE parent_user_id = ? AND sub_user_id = ?",
                SubAccountRecord.class,
                parentUserId,
                subUserId);
    }

    public Optional<SubAccountRecord> findBySubUserId(long subUserId) {
        return jdbc.queryOptional(
                SELECT_SQL + " WHERE sub_user_id = ?", SubAccountRecord.class, subUserId);
    }

    public boolean updateStatus(long parentUserId, long subUserId, String status) {
        return jdbc.update(
                        "UPDATE gateway_sub_account_relations SET status = ?, updated_at = now()"
                                + " WHERE parent_user_id = ? AND sub_user_id = ?",
                        status,
                        parentUserId,
                        subUserId)
                > 0;
    }

    public boolean updateStatusBySubUserId(long subUserId, String status) {
        return jdbc.update(
                        "UPDATE gateway_sub_account_relations SET status = ?, updated_at = now()"
                                + " WHERE sub_user_id = ?",
                        status,
                        subUserId)
                > 0;
    }
}
