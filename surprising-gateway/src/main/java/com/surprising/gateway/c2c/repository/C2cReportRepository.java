package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cAdminRows.Report;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import com.surprising.jpa.JpaSqlOperations;
import org.springframework.stereotype.Repository;

/** 只访问 c2c_reports。 */
@Repository
public class C2cReportRepository {
    private final JpaSqlOperations jdbc;

    public C2cReportRepository(JpaSqlOperations jdbc) { this.jdbc = jdbc; }

    public Optional<Report> find(UUID id, boolean lock) {
        return jdbc.query("SELECT * FROM c2c_reports WHERE report_id=?" + (lock ? " FOR UPDATE" : ""),
                (r, n) -> new Report(r.getObject("report_id", UUID.class), r.getLong("user_id"),
                        r.getLong("target_user_id"), r.getObject("order_id", UUID.class), r.getString("reason"),
                        r.getString("status"), r.getString("review_reason"), r.getTimestamp("created_at").toInstant()),
                id).stream().findFirst();
    }

    public void decide(UUID id, String status, String reason, long reviewer) {
        jdbc.update("UPDATE c2c_reports SET status=?,review_reason=?,reviewed_by=?,reviewed_at=now() WHERE report_id=?",
                status, reason, reviewer, id);
    }

    public List<Report> adminPage(String status, Long userId, int count, int offset) {
        return jdbc.query("""
                SELECT * FROM c2c_reports WHERE (CAST(? AS text) IS NULL OR status=?)
                    AND (CAST(? AS bigint) IS NULL OR user_id=? OR target_user_id=?)
                ORDER BY created_at DESC,report_id DESC LIMIT ? OFFSET ?
                """, (r, n) -> new Report(r.getObject("report_id", UUID.class), r.getLong("user_id"),
                        r.getLong("target_user_id"), r.getObject("order_id", UUID.class), r.getString("reason"),
                        r.getString("status"), r.getString("review_reason"), r.getTimestamp("created_at").toInstant()),
                status, status, userId, userId, userId, count, offset);
    }
    public long recentCount(long userId) {
        return jdbc.queryForObject("SELECT count(*) FROM c2c_reports WHERE user_id=? AND created_at>now()-interval '24 hours'",Long.class,userId);
    }
    public void insert(UUID id,long userId,long target,UUID orderId,String reason) {
        jdbc.update("INSERT INTO c2c_reports(report_id,user_id,target_user_id,order_id,reason) VALUES(?,?,?,?,?)",id,userId,target,orderId,reason);
    }
    public List<Report> byUser(long userId,int count,int offset) {
        return jdbc.query("SELECT * FROM c2c_reports WHERE user_id=? ORDER BY created_at DESC,report_id DESC LIMIT ? OFFSET ?",
                (r,n)->new Report(r.getObject("report_id",UUID.class),r.getLong("user_id"),r.getLong("target_user_id"),
                        r.getObject("order_id",UUID.class),r.getString("reason"),r.getString("status"),
                        r.getString("review_reason"),r.getTimestamp("created_at").toInstant()),userId,count,offset);
    }

}
