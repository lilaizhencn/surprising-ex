package com.surprising.gateway.provider.announcement.repository;

import com.surprising.gateway.provider.announcement.model.AnnouncementModels.*;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只访问gateway_announcement_translations。 */
@Repository
public class AnnouncementTranslationRepository {
    private final JdbcClient jdbc;
    private final JdbcTemplate batches;

    public AnnouncementTranslationRepository(JdbcTemplate batches) {
        this.batches = batches;
        this.jdbc = JdbcClient.create(batches);
    }

    public List<TranslationRow> findFor(List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        return jdbc.sql(
                        "SELECT announcement_id,locale,title,summary,body,body_html FROM"
                            + " gateway_announcement_translations WHERE announcement_id IN (:ids)"
                            + " ORDER BY announcement_id,locale")
                .param("ids", ids)
                .query((rs, n) ->
                        new TranslationRow(
                                rs.getLong("announcement_id"),
                                new Translation(
                                        rs.getString("locale"),
                                        rs.getString("title"),
                                        rs.getString("summary"),
                                        rs.getString("body"),
                                        rs.getString("body_html"))))
                .list();
    }

    public List<TranslationSummaryRow> findSummariesFor(List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        return jdbc.sql(
                        "SELECT announcement_id,locale,title,summary FROM"
                            + " gateway_announcement_translations WHERE announcement_id IN (:ids)"
                            + " ORDER BY announcement_id,locale")
                .param("ids", ids)
                .query((rs, n) ->
                        new TranslationSummaryRow(
                                rs.getLong("announcement_id"),
                                new TranslationSummary(
                                        rs.getString("locale"),
                                        rs.getString("title"),
                                        rs.getString("summary"))))
                .list();
    }

    public void replace(long id, List<Translation> translations) {
        jdbc.sql("DELETE FROM gateway_announcement_translations WHERE announcement_id=?")
                .params(id)
                .update();
        batches.batchUpdate(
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
