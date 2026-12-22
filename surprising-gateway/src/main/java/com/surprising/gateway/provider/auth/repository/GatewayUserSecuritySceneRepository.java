package com.surprising.gateway.provider.auth.repository;

import com.surprising.jdbc.JdbcRows;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class GatewayUserSecuritySceneRepository {
    private static final String COLS = "user_id, scene_code, enabled, created_at, updated_at";
    private final JdbcClient jdbc;

    public GatewayUserSecuritySceneRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<SceneRecord> find(long userId) {
        return jdbc.sql(
                        "SELECT "
                                + COLS
                                + " FROM gateway_user_security_scenes WHERE user_id = ? ORDER BY"
                                + " scene_code")
                .params(userId)
                .query(JdbcRows.mapperFor(SceneRecord.class))
                .list();
    }

    public Optional<SceneRecord> findOne(long userId, String sceneCode) {
        return find(userId).stream()
                .filter(scene -> scene.sceneCode().equals(sceneCode))
                .findFirst();
    }

    public SceneRecord upsert(long userId, String sceneCode, boolean enabled, Instant now) {
        return jdbc.sql(
                        """
                        INSERT INTO gateway_user_security_scenes (user_id, scene_code, enabled, created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?)
                        ON CONFLICT (user_id, scene_code) DO UPDATE SET enabled = EXCLUDED.enabled, updated_at = EXCLUDED.updated_at
                        RETURNING\
                        """
                                + " "
                                + COLS)
                .params(
                        userId,
                        sceneCode,
                        enabled,
                        JdbcRows.timestamp(now),
                        JdbcRows.timestamp(now))
                .query(JdbcRows.mapperFor(SceneRecord.class))
                .single();
    }

    public record SceneRecord(
            long userId, String sceneCode, boolean enabled, Instant createdAt, Instant updatedAt) {}
}
