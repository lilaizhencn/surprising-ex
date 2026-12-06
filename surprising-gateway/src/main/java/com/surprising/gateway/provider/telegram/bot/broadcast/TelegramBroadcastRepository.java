package com.surprising.gateway.provider.telegram.bot.broadcast;

import com.surprising.jpa.JpaSqlOperations;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Repository
public class TelegramBroadcastRepository {
    private static final String SELECT_BROADCAST =
            "SELECT broadcast_id, status, recipient_count, sent_count, failed_count, body_html,"
                    + " created_at, finished_at, error FROM gateway_telegram_broadcasts";
    private static final long CHAT_RECHECK_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final int MAX_REMEMBERED_CHATS = 4096;
    private final JpaSqlOperations jdbc;
    private final LongSupplier nanoTime;
    private final ConcurrentHashMap<String, RememberedChat> rememberedChats =
            new ConcurrentHashMap<>();

    private record RememberedChat(long chatId, long checkedAt) {}

    @Autowired
    public TelegramBroadcastRepository(JpaSqlOperations jdbc) {
        this(jdbc, System::nanoTime);
    }

    TelegramBroadcastRepository(JpaSqlOperations jdbc, LongSupplier nanoTime) {
        this.jdbc = jdbc;
        this.nanoTime = nanoTime;
    }

    public void rememberChat(String subject, long chatId) {
        long now = nanoTime.getAsLong();
        var prev = rememberedChats.get(subject);
        if (prev != null && prev.chatId() == chatId && now - prev.checkedAt() < CHAT_RECHECK_NANOS)
            return;
        jdbc.update(
                "INSERT INTO gateway_telegram_chats(subject, chat_id, updated_at) VALUES (?, ?,"
                    + " now()) ON CONFLICT (subject) DO UPDATE SET chat_id = EXCLUDED.chat_id,"
                    + " updated_at = now() WHERE gateway_telegram_chats.chat_id IS DISTINCT FROM"
                    + " EXCLUDED.chat_id",
                subject,
                chatId);
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            if (rememberedChats.size() >= MAX_REMEMBERED_CHATS) rememberedChats.clear();
            rememberedChats.put(subject, new RememberedChat(chatId, now));
        }
    }

    public long insert(long createdBy, String bodyHtml) {
        Long id =
                jdbc.queryForObject(
                        "INSERT INTO gateway_telegram_broadcasts(body_html, status,"
                            + " recipient_count, created_by) VALUES (?, 'QUEUED', 0, ?) RETURNING"
                            + " broadcast_id",
                        Long.class,
                        bodyHtml,
                        createdBy);
        Guards.rejectStateIf(id == null, "broadcast id was not returned");
        return id;
    }

    public int copyRecipients(long broadcastId) {
        return jdbc.update(
                """
                INSERT INTO gateway_telegram_broadcast_recipients(broadcast_id, subject, user_id, chat_id, status)
                SELECT ?, i.subject, i.user_id, COALESCE(c.chat_id, CASE WHEN i.subject ~ '^[0-9]{1,18}$' THEN i.subject::bigint END), 'PENDING'
                  FROM gateway_telegram_identities i LEFT JOIN gateway_telegram_chats c ON c.subject = i.subject
                 WHERE COALESCE(c.chat_id, CASE WHEN i.subject ~ '^[0-9]{1,18}$' THEN i.subject::bigint END) IS NOT NULL\
                """,
                broadcastId);
    }

    public BroadcastRow require(long broadcastId) {
        return jdbc.queryOptional(
                        SELECT_BROADCAST + " WHERE broadcast_id = ?",
                        BroadcastRow.class,
                        broadcastId)
                .orElseThrow(() -> new IllegalArgumentException("broadcast not found"));
    }

    public List<BroadcastRow> list() {
        return jdbc.query(
                SELECT_BROADCAST + " ORDER BY broadcast_id DESC LIMIT 30", BroadcastRow.class);
    }

    public void releaseStaleClaims() {
        jdbc.update(
                "UPDATE gateway_telegram_broadcast_recipients SET status = 'PENDING', claimed_at ="
                        + " NULL WHERE status = 'SENDING' AND claimed_at < now() - interval '2"
                        + " minutes'");
    }

    @Transactional
    public List<PendingSend> claim(int limit) {
        return jdbc.query(
                """
                WITH picked AS (SELECT broadcast_id, subject FROM gateway_telegram_broadcast_recipients WHERE status = 'PENDING' ORDER BY broadcast_id, subject LIMIT ? FOR UPDATE SKIP LOCKED),
                updated AS (UPDATE gateway_telegram_broadcast_recipients r SET status = 'SENDING', claimed_at = now() FROM picked WHERE r.broadcast_id = picked.broadcast_id AND r.subject = picked.subject RETURNING r.broadcast_id, r.subject, r.chat_id)
                SELECT u.broadcast_id, u.subject, u.chat_id, b.body_html AS html FROM updated u JOIN gateway_telegram_broadcasts b ON b.broadcast_id = u.broadcast_id\
                """,
                PendingSend.class,
                limit);
    }

    public void complete(long broadcastId, String subject, String status, String error) {
        jdbc.update(
                "UPDATE gateway_telegram_broadcast_recipients SET status = ?, error = ?, claimed_at"
                        + " = NULL WHERE broadcast_id = ? AND subject = ? AND status = 'SENDING'",
                status,
                error,
                broadcastId,
                subject);
    }

    public void seedCounts(long broadcastId, int recipientCount) {
        jdbc.update(
                "UPDATE gateway_telegram_broadcasts SET recipient_count = ?, status = ?,"
                    + " finished_at = CASE WHEN ? = 0 THEN now() ELSE NULL END WHERE broadcast_id ="
                    + " ?",
                recipientCount,
                recipientCount == 0 ? "COMPLETED" : "QUEUED",
                recipientCount,
                broadcastId);
    }

    public void failOutstanding(String error) {
        jdbc.update(
                "UPDATE gateway_telegram_broadcast_recipients SET status = 'FAILED', error = ?,"
                        + " claimed_at = NULL WHERE status IN ('PENDING', 'SENDING')",
                error);
        jdbc.update(
                "UPDATE gateway_telegram_broadcasts b SET failed_count = (SELECT count(*) FROM"
                    + " gateway_telegram_broadcast_recipients r WHERE r.broadcast_id ="
                    + " b.broadcast_id AND r.status = 'FAILED'), status = 'COMPLETED', error = ?,"
                    + " finished_at = COALESCE(b.finished_at, now()) WHERE b.status IN ('QUEUED',"
                    + " 'SENDING')",
                error);
    }

    @Transactional
    public void refresh(long broadcastId) {
        jdbc.queryForObject(
                "SELECT broadcast_id FROM gateway_telegram_broadcasts WHERE broadcast_id = ? FOR"
                        + " UPDATE",
                Long.class,
                broadcastId);
        jdbc.update(
                """
                UPDATE gateway_telegram_broadcasts b
                   SET sent_count = c.sent, failed_count = c.failed,
                       status = CASE WHEN c.outstanding > 0 THEN 'SENDING' ELSE 'COMPLETED' END,
                       finished_at = CASE WHEN c.outstanding > 0 THEN NULL ELSE COALESCE(b.finished_at, now()) END
                  FROM (SELECT count(*) FILTER (WHERE status = 'SENT') AS sent, count(*) FILTER (WHERE status = 'FAILED') AS failed,
                               count(*) FILTER (WHERE status IN ('PENDING', 'SENDING')) AS outstanding
                          FROM gateway_telegram_broadcast_recipients WHERE broadcast_id = ?) c WHERE b.broadcast_id = ?\
                """,
                broadcastId,
                broadcastId);
    }

    public record BroadcastRow(
            long broadcastId,
            String status,
            int recipientCount,
            int sentCount,
            int failedCount,
            String bodyHtml,
            Instant createdAt,
            Instant finishedAt,
            String error) {}

    public record PendingSend(long broadcastId, String subject, long chatId, String html) {}
}
