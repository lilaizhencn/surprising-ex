package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.model.AuthModels.NotificationView;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class UserNotificationRepository {
    private static final String COLS =
            "notification_id, category, title, body, read_at, created_at, route, route_params";
    private final JdbcClient jdbc;

    public UserNotificationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<NotificationView> findForUser(
            long userId, boolean unreadOnly, String category, int limit) {
        StringBuilder sql =
                new StringBuilder("SELECT ")
                        .append(COLS)
                        .append(" FROM gateway_user_notifications WHERE user_id = ?");
        if (unreadOnly) sql.append(" AND read_at IS NULL");
        if (Guards.hasText(category) && !category.equalsIgnoreCase("ALL")) {
            sql.append(" AND category = '").append(category.trim().toUpperCase()).append("'");
        }
        sql.append(" ORDER BY created_at DESC, notification_id DESC LIMIT ?");
        return jdbc.sql(sql.toString())
                .params(userId, limit)
                .query(JdbcRows.mapperFor(NotificationView.class))
                .list();
    }

    public List<NotificationView> findForUser(long userId, boolean unreadOnly, int limit) {
        return findForUser(userId, unreadOnly, null, limit);
    }

    public long countUnread(long userId) {
        Long count =
                jdbc.sql(
                                "SELECT count(*) FROM gateway_user_notifications WHERE user_id = ?"
                                        + " AND read_at IS NULL")
                        .params(userId)
                        .query(Long.class)
                        .single();
        return count != null ? count : 0L;
    }

    public Optional<NotificationView> markRead(long userId, long notificationId, Instant now) {
        return jdbc.sql(
                        "UPDATE gateway_user_notifications SET read_at = COALESCE(read_at, ?) WHERE"
                                + " user_id = ? AND notification_id = ? RETURNING "
                                + COLS)
                .params(JdbcRows.timestamp(now), userId, notificationId)
                .query(JdbcRows.mapperFor(NotificationView.class))
                .optional();
    }

    public int markAllRead(long userId, Instant now) {
        return jdbc.sql(
                        "UPDATE gateway_user_notifications SET read_at = ? WHERE user_id = ? AND"
                                + " read_at IS NULL")
                .params(JdbcRows.timestamp(now), userId)
                .update();
    }

    public long create(
            long userId,
            String category,
            String title,
            String body,
            String route,
            String routeParams,
            Instant now) {
        return jdbc.sql(
                        "INSERT INTO gateway_user_notifications (user_id, category, title, body,"
                                + " route, route_params, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)"
                                + " RETURNING notification_id")
                .params(userId, category, title, body, route, routeParams, JdbcRows.timestamp(now))
                .query(Long.class)
                .single();
    }

    public void create(long userId, String category, String title, String body, Instant now) {
        create(userId, category, title, body, null, null, now);
    }
}
