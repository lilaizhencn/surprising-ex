package com.surprising.gateway.provider.content.repository;

import com.surprising.gateway.provider.content.model.ContentMedia;
import com.surprising.jpa.JpaSqlOperations;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/** Only reads and writes gateway_content_media. */
@Repository
public class ContentMediaRepository {
    private static final JpaSqlOperations.RowMapper<ContentMedia> MEDIA_ROW = (rs, n) -> mapRow(rs);
    private final JpaSqlOperations jpa;

    public ContentMediaRepository(JpaSqlOperations jpa) {
        this.jpa = jpa;
    }

    public List<ContentMedia> findFor(List<UUID> ids) {
        if (ids.isEmpty()) return List.of();
        return jpa.query(
                "SELECT * FROM gateway_content_media WHERE media_id IN (:ids)",
                Map.of("ids", ids),
                MEDIA_ROW);
    }

    public List<UUID> lockForReference(List<UUID> ids) {
        if (ids.isEmpty()) return List.of();
        return jpa.query(
                "SELECT media_id FROM gateway_content_media WHERE media_id IN (:ids) ORDER BY"
                        + " media_id FOR KEY SHARE",
                Map.of("ids", ids),
                (rs, row) -> rs.getObject("media_id", UUID.class));
    }

    public Optional<ContentMedia> lockOldUnreferenced(Instant cutoff) {
        return jpa
                .query(
                        """
                        SELECT m.* FROM gateway_content_media m
                        WHERE m.created_at < ? AND NOT EXISTS
                          (SELECT 1 FROM gateway_content_media_references r WHERE r.media_id=m.media_id)
                        ORDER BY m.created_at,m.media_id LIMIT 1 FOR UPDATE OF m SKIP LOCKED
                        """,
                        MEDIA_ROW,
                        cutoff)
                .stream()
                .findFirst();
    }

    public void delete(UUID id) {
        jpa.update("DELETE FROM gateway_content_media WHERE media_id=?", id);
    }

    public void insert(ContentMedia media) {
        jpa.update(
                "INSERT INTO"
                    + " gateway_content_media(media_id,object_key,content_type,size_bytes,uploaded_by,created_at)"
                    + " VALUES (?,?,?,?,?,?)",
                media.mediaId(),
                media.objectKey(),
                media.contentType(),
                media.size(),
                media.uploadedBy(),
                media.createdAt());
    }

    public Optional<ContentMedia> find(UUID id) {
        return jpa
                .query("SELECT * FROM gateway_content_media WHERE media_id=?", MEDIA_ROW, id)
                .stream()
                .findFirst();
    }

    private static ContentMedia mapRow(ResultSet rs) throws SQLException {
        return new ContentMedia(
                rs.getObject("media_id", UUID.class),
                rs.getString("object_key"),
                rs.getString("content_type"),
                rs.getLong("size_bytes"),
                rs.getLong("uploaded_by"),
                rs.getTimestamp("created_at").toInstant());
    }
}
