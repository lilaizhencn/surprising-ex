package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.AdminCursorPage;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只负责 {@code gateway_support_ticket_notes} 表。 */
@Repository
public class SupportTicketNoteRepository {
    private static final List<AdminCursorPage.SortSpec> NOTE_SORTS =
            List.of(
                    new AdminCursorPage.SortSpec("createdAt", "created_at", "note_id", false),
                    new AdminCursorPage.SortSpec("createdAt", "created_at", "note_id", true));
    private final JdbcClient jdbc;

    public SupportTicketNoteRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public CursorPage<SupportTicketNote> notesPage(long ticketId, AuthPageQuery pageQuery) {
        var page =
                AuthCursorQueries.query(
                        jdbc,
                        "SELECT * FROM gateway_support_ticket_notes WHERE ticket_id = ?",
                        AuthCursorQueries.resolveSort(NOTE_SORTS, pageQuery),
                        pageQuery.after(),
                        pageQuery.limit(),
                        SupportTicketNote.class,
                        SupportTicketNote::createdAt,
                        SupportTicketNote::noteId,
                        ticketId);
        return new CursorPage<>(
                page.items(), page.nextCursor(), page.hasMore(), page.sort(), page.limit());
    }

    public SupportTicketNote addNote(
            long ticketId,
            long adminUserId,
            String noteType,
            String visibility,
            String body,
            Instant now) {
        return jdbc.sql(
                        "INSERT INTO gateway_support_ticket_notes (ticket_id, admin_user_id,"
                            + " note_type, visibility, body, created_at) VALUES (?, ?, ?, ?, ?, ?)"
                            + " RETURNING *")
                .params(ticketId, adminUserId, noteType, visibility, body, JdbcRows.timestamp(now))
                .query(JdbcRows.mapperFor(SupportTicketNote.class))
                .single();
    }
}
