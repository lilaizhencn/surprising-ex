package com.surprising.gateway.provider.subaccount.repository;

import com.surprising.gateway.provider.subaccount.model.SubAccountModels.SubAccountRecord;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.Guards;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class SubAccountRepository {
    private static final String SELECT_SQL =
            "SELECT id, parent_user_id, sub_user_id, sub_account_name, permissions, status,"
                    + " created_at FROM gateway_sub_account_relations";
    private final JdbcClient jdbc;

    public SubAccountRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public SubAccountRecord createRelation(
            long parentUserId, long subUserId, String subAccountName, String permissions) {
        return jdbc.sql(
                        """
                        INSERT INTO gateway_sub_account_relations(parent_user_id, sub_user_id, sub_account_name, permissions, status, created_at, updated_at)
                        VALUES (?, ?, ?, ?, 'ACTIVE', now(), now())
                        RETURNING id, parent_user_id, sub_user_id, sub_account_name, permissions, status, created_at\
                        """)
                .params(parentUserId, subUserId, subAccountName, permissions)
                .query(JdbcRows.mapperFor(SubAccountRecord.class))
                .single();
    }

    public List<SubAccountRecord> listByParent(long parentUserId) {
        return jdbc.sql(SELECT_SQL + " WHERE parent_user_id = ? ORDER BY created_at DESC")
                .params(parentUserId)
                .query(JdbcRows.mapperFor(SubAccountRecord.class))
                .list();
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
        return jdbc.sql(sql.toString())
                .params(JdbcRows.parameters(params.toArray()))
                .query(JdbcRows.mapperFor(SubAccountRecord.class))
                .list();
    }

    public Optional<SubAccountRecord> findRelation(long parentUserId, long subUserId) {
        return jdbc.sql(SELECT_SQL + " WHERE parent_user_id = ? AND sub_user_id = ?")
                .params(parentUserId, subUserId)
                .query(JdbcRows.mapperFor(SubAccountRecord.class))
                .optional();
    }

    public Optional<SubAccountRecord> findBySubUserId(long subUserId) {
        return jdbc.sql(SELECT_SQL + " WHERE sub_user_id = ?")
                .params(subUserId)
                .query(JdbcRows.mapperFor(SubAccountRecord.class))
                .optional();
    }

    public boolean updateStatus(long parentUserId, long subUserId, String status) {
        return jdbc.sql(
                                "UPDATE gateway_sub_account_relations SET status = ?, updated_at ="
                                        + " now() WHERE parent_user_id = ? AND sub_user_id = ?")
                        .params(status, parentUserId, subUserId)
                        .update()
                > 0;
    }

    public boolean updateStatusBySubUserId(long subUserId, String status) {
        return jdbc.sql(
                                "UPDATE gateway_sub_account_relations SET status = ?, updated_at ="
                                        + " now() WHERE sub_user_id = ?")
                        .params(status, subUserId)
                        .update()
                > 0;
    }
}
