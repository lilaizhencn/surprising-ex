package com.surprising.gateway.provider.legal.repository;

import com.surprising.gateway.provider.legal.model.LegalModels.*;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Only writes gateway_legal_translations. The service permits replacement only for a locked draft.
 */
@Repository
public class LegalTranslationRepository {
    private final JdbcClient jdbc;
    private final JdbcTemplate batches;

    public LegalTranslationRepository(JdbcTemplate batches) {
        this.batches = batches;
        this.jdbc = JdbcClient.create(batches);
    }

    public void replace(long id, List<Translation> translations) {
        jdbc.sql("DELETE FROM gateway_legal_translations WHERE revision_id=?").params(id).update();
        batches.batchUpdate(
                "INSERT INTO gateway_legal_translations(revision_id,locale,title,body_html) VALUES"
                        + " (?,?,?,?)",
                translations.stream()
                        .map(t -> new Object[] {id, t.locale(), t.title(), t.bodyHtml()})
                        .toList());
    }

    public List<TranslationRow> findFor(List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        return jdbc.sql(
                        "SELECT * FROM gateway_legal_translations WHERE revision_id IN (:ids) ORDER"
                                + " BY revision_id,locale")
                .param("ids", ids)
                .query((rs, n) ->
                        new TranslationRow(
                                rs.getLong("revision_id"),
                                new Translation(
                                        rs.getString("locale"),
                                        rs.getString("title"),
                                        rs.getString("body_html"))))
                .list();
    }

    public boolean hasLocale(long id, String locale) {
        return Boolean.TRUE.equals(
                jdbc.sql(
                                "SELECT EXISTS(SELECT 1 FROM gateway_legal_translations WHERE"
                                        + " revision_id=? AND locale=?)")
                        .params(id, locale)
                        .query(Boolean.class)
                        .single());
    }
}
