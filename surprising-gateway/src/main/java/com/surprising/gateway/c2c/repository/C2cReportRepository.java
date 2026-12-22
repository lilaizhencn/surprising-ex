package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cAdminRows.Report;
import com.surprising.jdbc.JdbcRows;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只访问 c2c_reports。 */
@Repository
public class C2cReportRepository {
    private final JdbcClient jdbc;

    public C2cReportRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Report> find(UUID id, boolean lock) {
        return jdbc.sql("SELECT * FROM c2c_reports WHERE report_id=?" + (lock ? " FOR UPDATE" : ""))
                .params(id)
                .query(JdbcRows.mapperFor(Report.class))
                .optional();
    }

    public void decide(UUID id, String status, String reason, long reviewer) {
        jdbc.sql(
                        "UPDATE c2c_reports SET status=?, review_reason=?, reviewed_by=?,"
                                + " reviewed_at=now() WHERE report_id=?")
                .params(status, reason, reviewer, id)
                .update();
    }

    public List<Report> adminPage(String status, Long userId, int count, int offset) {
        return jdbc.sql(
                        """
                        SELECT * FROM c2c_reports WHERE (CAST(? AS text) IS NULL OR status=?)
                            AND (CAST(? AS bigint) IS NULL OR user_id=? OR target_user_id=?)
                        ORDER BY created_at DESC, report_id DESC LIMIT ? OFFSET ?
                        """)
                .params(status, status, userId, userId, userId, count, offset)
                .query(JdbcRows.mapperFor(Report.class))
                .list();
    }

    public long recentCount(long userId) {
        return jdbc.sql(
                        "SELECT count(*) FROM c2c_reports WHERE user_id=? AND"
                                + " created_at>now()-interval '24 hours'")
                .params(userId)
                .query(Long.class)
                .single();
    }

    public void insert(UUID id, long userId, long target, UUID orderId, String reason) {
        jdbc.sql(
                        "INSERT INTO c2c_reports(report_id, user_id, target_user_id, order_id,"
                                + " reason) VALUES(?, ?, ?, ?, ?)")
                .params(id, userId, target, orderId, reason)
                .update();
    }

    public List<Report> byUser(long userId, int count, int offset) {
        return jdbc.sql(
                        "SELECT * FROM c2c_reports WHERE user_id=? ORDER BY created_at DESC,"
                                + " report_id DESC LIMIT ? OFFSET ?")
                .params(userId, count, offset)
                .query(JdbcRows.mapperFor(Report.class))
                .list();
    }
}
