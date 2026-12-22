package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.AdminCursorPage;
import java.time.Instant;
import java.util.List;
import java.util.function.Function;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只负责 {@code gateway_support_tickets} 表。 */
@Repository
public class SupportTicketRepository {
    private static final List<AdminCursorPage.SortSpec> TICKET_SORTS =
            List.of(
                    new AdminCursorPage.SortSpec("updatedAt", "updated_at", "ticket_id", true),
                    new AdminCursorPage.SortSpec("updatedAt", "updated_at", "ticket_id", false),
                    new AdminCursorPage.SortSpec("createdAt", "created_at", "ticket_id", true),
                    new AdminCursorPage.SortSpec("createdAt", "created_at", "ticket_id", false));
    private final JdbcClient jdbc;

    public SupportTicketRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public CursorPage<SupportTicket> ticketsPage(
            Long userId, String status, AuthPageQuery pageQuery) {
        var sort = AuthCursorQueries.resolveSort(TICKET_SORTS, pageQuery);
        Function<SupportTicket, Instant> ts =
                "createdAt".equals(sort.field())
                        ? SupportTicket::createdAt
                        : SupportTicket::updatedAt;
        var page =
                AuthCursorQueries.query(
                        jdbc,
                        "SELECT * FROM gateway_support_tickets WHERE (CAST(? AS text) IS NULL OR"
                                + " user_id = ?) AND (CAST(? AS text) IS NULL OR status = ?)",
                        sort,
                        pageQuery.after(),
                        pageQuery.limit(),
                        SupportTicket.class,
                        ts,
                        SupportTicket::ticketId,
                        userId,
                        userId,
                        status,
                        status);
        return new CursorPage<>(
                page.items(), page.nextCursor(), page.hasMore(), page.sort(), page.limit());
    }

    public SupportTicket createTicket(
            long userId,
            String priority,
            String category,
            String title,
            Long assignedAdminUserId,
            long createdByUserId,
            Instant now) {
        return jdbc.sql(
                        "INSERT INTO gateway_support_tickets (user_id, status, priority, category,"
                            + " title, assigned_admin_user_id, created_by_user_id, created_at,"
                            + " updated_at) VALUES (?, 'OPEN', ?, ?, ?, ?, ?, ?, ?) RETURNING *")
                .params(
                        userId,
                        priority,
                        category,
                        title,
                        assignedAdminUserId,
                        createdByUserId,
                        JdbcRows.timestamp(now),
                        JdbcRows.timestamp(now))
                .query(JdbcRows.mapperFor(SupportTicket.class))
                .single();
    }

    /** resolvedByUserId 为空时保留上一处理人；关闭时间按 Service 提供的事实写入或清空。 */
    public SupportTicket updateStatus(
            long ticketId, String status, Long resolvedByUserId, Instant closedAt, Instant now) {
        return jdbc.sql(
                        "UPDATE gateway_support_tickets SET status = ?, resolved_by_user_id ="
                                + " COALESCE(?, resolved_by_user_id), closed_at = ?, updated_at = ?"
                                + " WHERE ticket_id = ? RETURNING *")
                .params(
                        status,
                        resolvedByUserId,
                        JdbcRows.timestamp(closedAt),
                        JdbcRows.timestamp(now),
                        ticketId)
                .query(JdbcRows.mapperFor(SupportTicket.class))
                .single();
    }
}
