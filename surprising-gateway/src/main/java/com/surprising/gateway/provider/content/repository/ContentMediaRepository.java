package com.surprising.gateway.provider.content.repository;

import com.surprising.gateway.provider.content.model.ContentMedia;
import com.surprising.jdbc.JdbcRows;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Only reads and writes gateway_content_media. */
@Repository
public class ContentMediaRepository {
    private static final RowMapper<ContentMedia> MEDIA_ROW = (rs, n) -> mapRow(rs);
    private final JdbcClient jdbc;

    public ContentMediaRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<ContentMedia> findFor(List<UUID> ids) {
        if (ids.isEmpty()) return List.of();
        return jdbc.sql("SELECT * FROM gateway_content_media WHERE media_id IN (:ids)")
                .param("ids", ids)
                .query(MEDIA_ROW)
                .list();
    }

    public List<UUID> lockForReference(List<UUID> ids) {
        if (ids.isEmpty()) return List.of();
        return jdbc.sql(
                        "SELECT media_id FROM gateway_content_media WHERE media_id IN (:ids) ORDER"
                                + " BY media_id FOR KEY SHARE")
                .param("ids", ids)
                .query((rs, row) -> rs.getObject("media_id", UUID.class))
                .list();
    }

    public Optional<ContentMedia> lockOldUnreferenced(Instant cutoff) {
        return jdbc
                .sql(
                        """
                        SELECT m.* FROM gateway_content_media m
                        WHERE m.created_at < ? AND NOT EXISTS
                          (SELECT 1 FROM gateway_content_media_references r WHERE r.media_id=m.media_id)
                        ORDER BY m.created_at,m.media_id LIMIT 1 FOR UPDATE OF m SKIP LOCKED
                        """)
                .params(JdbcRows.timestamp(cutoff))
                .query(MEDIA_ROW)
                .list()
                .stream()
                .findFirst();
    }

    public void delete(UUID id) {
        jdbc.sql("DELETE FROM gateway_content_media WHERE media_id=?").params(id).update();
    }

    public void insert(ContentMedia media) {
        jdbc.sql(
                        "INSERT INTO"
                            + " gateway_content_media(media_id,object_key,content_type,size_bytes,uploaded_by,created_at)"
                            + " VALUES (?,?,?,?,?,?)")
                .params(
                        media.mediaId(),
                        media.objectKey(),
                        media.contentType(),
                        media.size(),
                        media.uploadedBy(),
                        JdbcRows.timestamp(media.createdAt()))
                .update();
    }

    public Optional<ContentMedia> find(UUID id) {
        return jdbc
                .sql("SELECT * FROM gateway_content_media WHERE media_id=?")
                .params(id)
                .query(MEDIA_ROW)
                .list()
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
