package com.surprising.gateway.provider.announcement.repository;

import com.surprising.gateway.provider.announcement.model.AnnouncementModels.*;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.Guards;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 仅写gateway_announcements；必要关联读取各方法说明分页与可见性用途。 */
@Repository
public class AnnouncementRepository {
    private static final String CLIENT_WHERE =
            """
            WHERE a.status = 'PUBLISHED' AND a.starts_at <= ? AND (a.expires_at IS NULL OR a.expires_at > ?)
              AND EXISTS (SELECT 1 FROM gateway_announcement_targets p WHERE p.announcement_id = a.announcement_id AND p.target_type = 'PRODUCT_LINE' AND (p.target_value = 'ALL' OR ? = 'ALL' OR p.target_value = ?))
              AND EXISTS (SELECT 1 FROM gateway_announcement_targets c WHERE c.announcement_id = a.announcement_id AND c.target_type = 'PLATFORM' AND (c.target_value = 'ALL' OR c.target_value = ?))
              AND EXISTS (SELECT 1 FROM gateway_announcement_targets s WHERE s.announcement_id = a.announcement_id AND s.target_type = 'PLACEMENT' AND (s.target_value = 'ALL' OR s.target_value = ?))\
            """;

    private static final String CLIENT_SELECT =
            """
            SELECT a.*, t.locale AS content_locale, t.title, t.summary, t.body, t.body_html, r.read_at
              FROM gateway_announcements a
              JOIN LATERAL (
                SELECT tr.locale, tr.title, tr.summary, tr.body, tr.body_html FROM gateway_announcement_translations tr
                 WHERE tr.announcement_id = a.announcement_id
                 ORDER BY CASE WHEN tr.locale = ? THEN 0 WHEN tr.locale = ? THEN 1 WHEN tr.locale = 'en-US' THEN 2 WHEN tr.locale = 'zh-CN' THEN 3 ELSE 4 END, tr.locale LIMIT 1
              ) t ON TRUE
              LEFT JOIN gateway_announcement_reads r ON r.announcement_id = a.announcement_id AND r.user_id = ?
            """
                    + CLIENT_WHERE;

    private static final RowMapper<BaseRow> BASE_ROW = (rs, n) -> baseRow(rs);
    private static final RowMapper<ClientRow> CLIENT_ROW =
            (rs, n) ->
                    new ClientRow(
                            baseRow(rs),
                            rs.getString("content_locale"),
                            rs.getString("title"),
                            rs.getString("summary"),
                            rs.getString("body"),
                            rs.getString("body_html"),
                            JdbcRows.toInstant(rs, "read_at"));

    private final JdbcClient jdbc;

    public AnnouncementRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public AdminRows listAdmin(String status, String query, int offset, int limit) {
        String state = blankToNull(status),
                phrase = blankToNull(query),
                like = phrase == null ? null : "%" + phrase + "%";
        String where =
                " WHERE (?::text IS NULL OR a.status = ?) AND (?::text IS NULL OR EXISTS (SELECT 1"
                    + " FROM gateway_announcement_translations t WHERE t.announcement_id ="
                    + " a.announcement_id AND (t.title ILIKE ? OR t.summary ILIKE ? OR t.body ILIKE"
                    + " ?)))";
        Integer count =
                jdbc.sql("SELECT count(*) FROM gateway_announcements a" + where)
                        .params(state, state, phrase, like, like, like)
                        .query(Integer.class)
                        .single();
        List<BaseRow> rows =
                jdbc.sql(
                                "SELECT a.* FROM gateway_announcements a"
                                        + where
                                        + " ORDER BY a.updated_at DESC, a.announcement_id DESC"
                                        + " LIMIT ? OFFSET ?")
                        .params(state, state, phrase, like, like, like, limit, offset)
                        .query(BASE_ROW)
                        .list();
        return new AdminRows(Guards.orElse(count, 0), rows);
    }

    public Optional<BaseRow> find(long id) {
        return jdbc.sql("SELECT * FROM gateway_announcements WHERE announcement_id=?")
                .params(id)
                .query(BASE_ROW)
                .optional();
    }

    public boolean lockForReading(long id) {
        return jdbc.sql(
                        "SELECT announcement_id FROM gateway_announcements WHERE announcement_id=?"
                                + " FOR SHARE")
                .params(id)
                .query(Long.class)
                .optional()
                .isPresent();
    }

    public long create(Content r, long actorId, Instant now) {
        Long id =
                jdbc.sql(
                                "INSERT INTO gateway_announcements (category, status, priority,"
                                    + " starts_at, expires_at, version, created_by, updated_by,"
                                    + " created_at, updated_at) VALUES (?, 'DRAFT', ?, ?, ?, 1, ?,"
                                    + " ?, ?, ?) RETURNING announcement_id")
                        .params(
                                r.category(),
                                r.priority(),
                                JdbcRows.timestamp(r.startsAt()),
                                JdbcRows.timestamp(r.expiresAt()),
                                actorId,
                                actorId,
                                JdbcRows.timestamp(now),
                                JdbcRows.timestamp(now))
                        .query(Long.class)
                        .single();
        Guards.rejectStateIf(id == null, "announcement ID was not generated");
        return id;
    }

    public boolean update(long id, Content r, long expectedVersion, long actorId, Instant now) {
        return jdbc.sql(
                                "UPDATE gateway_announcements SET category = ?, priority = ?,"
                                    + " starts_at = ?, expires_at = ?, status = CASE WHEN status ="
                                    + " 'WITHDRAWN' THEN 'DRAFT' ELSE status END, version = version"
                                    + " + 1, updated_by = ?, updated_at = ? WHERE announcement_id ="
                                    + " ? AND version = ?")
                        .params(
                                r.category(),
                                r.priority(),
                                JdbcRows.timestamp(r.startsAt()),
                                JdbcRows.timestamp(r.expiresAt()),
                                actorId,
                                JdbcRows.timestamp(now),
                                id,
                                expectedVersion)
                        .update()
                == 1;
    }

    public boolean publish(long id, long expectedVersion, long actorId, Instant now) {
        return jdbc.sql(
                                "UPDATE gateway_announcements SET status = 'PUBLISHED', version ="
                                        + " version + 1, updated_by = ?, updated_at = ? WHERE"
                                        + " announcement_id = ? AND version = ? AND status IN"
                                        + " ('DRAFT','PUBLISHED')")
                        .params(actorId, JdbcRows.timestamp(now), id, expectedVersion)
                        .update()
                == 1;
    }

    public boolean withdraw(long id, long expectedVersion, long actorId, Instant now) {
        return jdbc.sql(
                                "UPDATE gateway_announcements SET status = 'WITHDRAWN', version ="
                                        + " version + 1, updated_by = ?, updated_at = ? WHERE"
                                        + " announcement_id = ? AND version = ? AND status <>"
                                        + " 'WITHDRAWN'")
                        .params(actorId, JdbcRows.timestamp(now), id, expectedVersion)
                        .update()
                == 1;
    }

    public List<ClientRow> listClient(
            ClientFilter f, Long userId, int offset, int limit, Instant now) {
        return jdbc.sql(
                        CLIENT_SELECT
                                + " ORDER BY a.priority DESC, a.starts_at DESC, a.announcement_id"
                                + " DESC LIMIT ? OFFSET ?")
                .params(
                        f.locale(),
                        f.baseLocale(),
                        userId,
                        JdbcRows.timestamp(now),
                        JdbcRows.timestamp(now),
                        f.productLine(),
                        f.productLine(),
                        f.platform(),
                        f.placement(),
                        limit,
                        offset)
                .query(CLIENT_ROW)
                .list();
    }

    public int countClient(ClientFilter f, Long userId, boolean unreadOnly, Instant now) {
        String unread =
                unreadOnly
                        ? " AND ?::bigint IS NOT NULL AND NOT EXISTS (SELECT 1 FROM"
                                + " gateway_announcement_reads ur WHERE ur.announcement_id ="
                                + " a.announcement_id AND ur.user_id = ?)"
                        : "";
        Object[] args =
                unreadOnly
                        ? new Object[] {
                            now,
                            now,
                            f.productLine(),
                            f.productLine(),
                            f.platform(),
                            f.placement(),
                            userId,
                            userId
                        }
                        : new Object[] {
                            now, now, f.productLine(), f.productLine(), f.platform(), f.placement()
                        };
        Integer count =
                jdbc.sql("SELECT count(*) FROM gateway_announcements a " + CLIENT_WHERE + unread)
                        .params(JdbcRows.parameters(args))
                        .query(Integer.class)
                        .single();
        return Guards.orElse(count, 0);
    }

    public Optional<ClientRow> findClient(long id, ClientFilter f, Long userId, Instant now) {
        return jdbc.sql(CLIENT_SELECT + " AND a.announcement_id = ? LIMIT 1")
                .params(
                        f.locale(),
                        f.baseLocale(),
                        userId,
                        JdbcRows.timestamp(now),
                        JdbcRows.timestamp(now),
                        f.productLine(),
                        f.productLine(),
                        f.platform(),
                        f.placement(),
                        id)
                .query(CLIENT_ROW)
                .optional();
    }

    private static BaseRow baseRow(ResultSet rs) throws SQLException {
        return new BaseRow(
                rs.getLong("announcement_id"),
                rs.getString("category"),
                rs.getString("status"),
                rs.getInt("priority"),
                JdbcRows.toInstant(rs, "starts_at"),
                JdbcRows.toInstant(rs, "expires_at"),
                rs.getLong("version"),
                rs.getLong("created_by"),
                rs.getLong("updated_by"),
                JdbcRows.toInstant(rs, "created_at"),
                JdbcRows.toInstant(rs, "updated_at"));
    }

    private static String blankToNull(String v) {
        return Guards.isBlank(v) ? null : v.trim();
    }
}
