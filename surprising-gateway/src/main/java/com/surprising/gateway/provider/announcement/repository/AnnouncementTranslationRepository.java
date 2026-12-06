package com.surprising.gateway.provider.announcement.repository;

import com.surprising.gateway.provider.announcement.model.AnnouncementModels.*;
import com.surprising.jpa.JpaSqlOperations;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Repository;

/** 只访问gateway_announcement_translations。 */
@Repository
public class AnnouncementTranslationRepository {
    private final JpaSqlOperations jpa;

    public AnnouncementTranslationRepository(JpaSqlOperations jpa) {
        this.jpa = jpa;
    }

    public List<TranslationRow> findFor(List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        return jpa.query(
                "SELECT announcement_id,locale,title,summary,body,body_html FROM"
                    + " gateway_announcement_translations WHERE announcement_id IN (:ids) ORDER BY"
                    + " announcement_id,locale",
                Map.of("ids", ids),
                (rs, n) ->
                        new TranslationRow(
                                rs.getLong("announcement_id"),
                                new Translation(
                                        rs.getString("locale"),
                                        rs.getString("title"),
                                        rs.getString("summary"),
                                        rs.getString("body"),
                                        rs.getString("body_html"))));
    }

    public List<TranslationSummaryRow> findSummariesFor(List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        return jpa.query(
                "SELECT announcement_id,locale,title,summary FROM gateway_announcement_translations"
                        + " WHERE announcement_id IN (:ids) ORDER BY announcement_id,locale",
                Map.of("ids", ids),
                (rs, n) ->
                        new TranslationSummaryRow(
                                rs.getLong("announcement_id"),
                                new TranslationSummary(
                                        rs.getString("locale"),
                                        rs.getString("title"),
                                        rs.getString("summary"))));
    }

    public void replace(long id, List<Translation> translations) {
        jpa.update("DELETE FROM gateway_announcement_translations WHERE announcement_id=?", id);
        jpa.batchUpdate(
                "INSERT INTO"
                    + " gateway_announcement_translations(announcement_id,locale,title,summary,body,body_html)"
                    + " VALUES (?,?,?,?,?,?)",
                translations.stream()
                        .map(t ->
                                new Object[] {
                                    id, t.locale(), t.title(), t.summary(), t.body(), t.bodyHtml()
                                })
                        .toList());
    }
}
