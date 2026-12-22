package com.surprising.gateway.provider.content.repository;

import com.surprising.trading.api.utils.Guards;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ContentMediaReferenceRepository {
    private final JdbcClient jdbc;
    private final JdbcTemplate batches;

    public ContentMediaReferenceRepository(JdbcTemplate batches) {
        this.batches = batches;
        this.jdbc = JdbcClient.create(batches);
    }

    public boolean exists(UUID mediaId) {
        return Boolean.TRUE.equals(
                jdbc.sql(
                                "SELECT EXISTS(SELECT 1 FROM gateway_content_media_references WHERE"
                                        + " media_id=?)")
                        .params(mediaId)
                        .query(Boolean.class)
                        .single());
    }

    public void replace(String ownerType, long ownerId, List<UUID> mediaIds) {
        Guards.rejectIf(
                !List.of("ANNOUNCEMENT", "LEGAL").contains(ownerType) || ownerId < 1,
                "invalid article owner");
        jdbc.sql("DELETE FROM gateway_content_media_references WHERE owner_type=? AND owner_id=?")
                .params(ownerType, ownerId)
                .update();
        batches.batchUpdate(
                "INSERT INTO gateway_content_media_references(owner_type,owner_id,media_id) VALUES"
                        + " (?,?,?)",
                mediaIds,
                100,
                (statement, id) -> {
                    statement.setString(1, ownerType);
                    statement.setLong(2, ownerId);
                    statement.setObject(3, id);
                });
    }
}
