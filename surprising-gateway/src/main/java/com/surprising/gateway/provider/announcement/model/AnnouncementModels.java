package com.surprising.gateway.provider.announcement.model;

import java.time.Instant;
import java.util.List;

public final class AnnouncementModels {
    private AnnouncementModels() {}

    public record TranslationInput(
            String locale, String title, String summary, String body, String bodyHtml) {}

    public record SaveRequest(
            String category,
            Integer priority,
            List<String> placements,
            List<String> productLines,
            List<String> platforms,
            Instant startsAt,
            Instant expiresAt,
            List<TranslationInput> translations,
            Long version) {}

    public record WithdrawRequest(String reason, Long version) {}

    public record PublishRequest(String reason, Long version) {}

    public record Translation(
            String locale, String title, String summary, String body, String bodyHtml) {}

    public record Announcement(
            long announcementId,
            String category,
            String status,
            int priority,
            List<String> placements,
            List<String> productLines,
            List<String> platforms,
            Instant startsAt,
            Instant expiresAt,
            long version,
            List<Translation> translations,
            String locale,
            String title,
            String summary,
            String body,
            String bodyHtml,
            Instant readAt,
            Instant createdAt,
            Instant updatedAt,
            String effectiveStatus) {}

    public record TranslationSummary(String locale, String title, String summary) {}

    public record AdminSummary(
            long announcementId,
            String category,
            String status,
            int priority,
            List<String> placements,
            List<String> productLines,
            List<String> platforms,
            Instant startsAt,
            Instant expiresAt,
            long version,
            List<TranslationSummary> translations,
            Instant createdAt,
            Instant updatedAt,
            String effectiveStatus) {}

    public record AdminPage(
            int count, List<AdminSummary> announcements, int offset, int limit, boolean hasMore) {}

    public record ClientPage(
            List<Announcement> announcements,
            int unreadCount,
            int offset,
            int limit,
            boolean hasMore) {}

    public record AuditEntry(
            long auditId,
            long announcementId,
            String action,
            long adminUserId,
            String adminUsername,
            String reason,
            String snapshot,
            Instant createdAt) {}

    public record Content(
            String category,
            int priority,
            List<String> placements,
            List<String> productLines,
            List<String> platforms,
            Instant startsAt,
            Instant expiresAt,
            List<Translation> translations) {
        public Content {
            placements = List.copyOf(placements);
            productLines = List.copyOf(productLines);
            platforms = List.copyOf(platforms);
            translations = List.copyOf(translations);
        }
    }

    public record ClientFilter(
            String locale,
            String baseLocale,
            String productLine,
            String platform,
            String placement) {}

    public record BaseRow(
            long id,
            String category,
            String status,
            int priority,
            Instant startsAt,
            Instant expiresAt,
            long version,
            long createdBy,
            long updatedBy,
            Instant createdAt,
            Instant updatedAt) {}

    public record ClientRow(
            BaseRow base,
            String locale,
            String title,
            String summary,
            String body,
            String bodyHtml,
            Instant readAt) {}

    public record AdminRows(int count, List<BaseRow> rows) {}

    public record TranslationRow(long announcementId, Translation translation) {}

    public record TranslationSummaryRow(long announcementId, TranslationSummary translation) {}

    public record TargetRow(long announcementId, String type, String value) {}
}
