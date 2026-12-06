package com.surprising.gateway.provider.auth.repository;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.jpa.JpaSqlOperations;
import com.surprising.trading.api.utils.AdminCursorPage;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Repository;

/** 只负责 {@code gateway_support_ticket_notes} 表。 */
@Repository
public class SupportTicketNoteRepository {
    private static final List<AdminCursorPage.SortSpec> NOTE_SORTS =
            List.of(
                    new AdminCursorPage.SortSpec("createdAt", "created_at", "note_id", false),
                    new AdminCursorPage.SortSpec("createdAt", "created_at", "note_id", true));
    private final JpaSqlOperations jdbcTemplate;

    public SupportTicketNoteRepository(JpaSqlOperations jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public CursorPage<SupportTicketNote> notesPage(long ticketId, AuthPageQuery pageQuery) {
        var page =
                AuthCursorQueries.query(
                        jdbcTemplate,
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
        return jdbcTemplate.queryForObject(
                "INSERT INTO gateway_support_ticket_notes (ticket_id, admin_user_id, note_type,"
                        + " visibility, body, created_at) VALUES (?, ?, ?, ?, ?, ?) RETURNING *",
                SupportTicketNote.class,
                ticketId,
                adminUserId,
                noteType,
                visibility,
                body,
                now);
    }
}
