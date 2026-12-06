package com.surprising.gateway.provider.telegram.bot.broadcast;

import com.surprising.gateway.provider.telegram.bot.broadcast.TelegramBroadcastRepository.*;
import com.surprising.gateway.provider.telegram.bot.client.TelegramBotClient;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TelegramBroadcastService {
    private final TelegramBroadcastRepository broadcasts;
    private final TelegramBotClient bot;
    private final LongSupplier nanoTime;
    private final AtomicBoolean draining = new AtomicBoolean(false);
    private long nextUnconfiguredCheck;
    private boolean unconfiguredChecked;

    @Autowired
    public TelegramBroadcastService(TelegramBroadcastRepository broadcasts, TelegramBotClient bot) {
        this(broadcasts, bot, System::nanoTime);
    }

    TelegramBroadcastService(
            TelegramBroadcastRepository broadcasts, TelegramBotClient bot, LongSupplier nanoTime) {
        this.broadcasts = broadcasts;
        this.bot = bot;
        this.nanoTime = nanoTime;
    }

    @Transactional
    public BroadcastView create(long adminUserId, String html) {
        String body = TelegramHtml.toTelegram(html);
        Guards.rejectIf(body.isBlank(), "通知正文不能为空");
        Guards.rejectIf(body.length() > TelegramHtml.MAX_LENGTH, "通知超过 Telegram 单条 4096 字符上限");
        long id = broadcasts.insert(adminUserId, body);
        broadcasts.seedCounts(id, broadcasts.copyRecipients(id));
        return view(broadcasts.require(id));
    }

    public List<BroadcastView> list() {
        return broadcasts.list().stream().map(TelegramBroadcastService::view).toList();
    }

    public void drain() {
        if (!draining.compareAndSet(false, true)) return;
        try {
            if (!bot.isConfigured()) {
                long now = nanoTime.getAsLong();
                if (!unconfiguredChecked || now - nextUnconfiguredCheck >= 0) {
                    broadcasts.failOutstanding("Telegram Bot 未配置，通知没有发出");
                    nextUnconfiguredCheck = now + TimeUnit.SECONDS.toNanos(30);
                    unconfiguredChecked = true;
                }
                return;
            }
            unconfiguredChecked = false;
            broadcasts.releaseStaleClaims();
            Set<Long> touched = new LinkedHashSet<>();
            for (PendingSend row : broadcasts.claim(15)) {
                var outcome = bot.sendHtml(row.chatId(), row.html());
                touched.add(row.broadcastId());
                if (!outcome.retry()) {
                    broadcasts.complete(
                            row.broadcastId(),
                            row.subject(),
                            outcome.accepted() ? "SENT" : "FAILED",
                            outcome.accepted() ? null : outcome.error());
                }
            }
            touched.forEach(broadcasts::refresh);
        } finally {
            draining.set(false);
        }
    }

    private static BroadcastView view(BroadcastRow r) {
        return new BroadcastView(
                r.broadcastId(),
                r.status(),
                r.recipientCount(),
                r.sentCount(),
                r.failedCount(),
                TelegramHtml.preview(r.bodyHtml()),
                r.createdAt(),
                r.finishedAt(),
                r.error());
    }

    public record BroadcastView(
            long broadcastId,
            String status,
            int recipientCount,
            int sentCount,
            int failedCount,
            String preview,
            Instant createdAt,
            Instant finishedAt,
            String error) {}
}
