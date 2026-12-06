package com.surprising.gateway.provider.auth.repository;

import com.surprising.jpa.JpaSqlOperations;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Repository;

@Repository
public class GatewayUserSecuritySceneRepository {
    private static final String COLS = "user_id, scene_code, enabled, created_at, updated_at";
    private final JpaSqlOperations jdbcTemplate;

    public GatewayUserSecuritySceneRepository(JpaSqlOperations jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public List<SceneRecord> find(long userId) {
        return jdbcTemplate.query(
                "SELECT "
                        + COLS
                        + " FROM gateway_user_security_scenes WHERE user_id = ? ORDER BY"
                        + " scene_code",
                SceneRecord.class,
                userId);
    }

    public Optional<SceneRecord> findOne(long userId, String sceneCode) {
        return find(userId).stream()
                .filter(scene -> scene.sceneCode().equals(sceneCode))
                .findFirst();
    }

    public SceneRecord upsert(long userId, String sceneCode, boolean enabled, Instant now) {
        return jdbcTemplate.queryForObject(
                """
                INSERT INTO gateway_user_security_scenes (user_id, scene_code, enabled, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (user_id, scene_code) DO UPDATE SET enabled = EXCLUDED.enabled, updated_at = EXCLUDED.updated_at
                RETURNING\
                """
                        + " "
                        + COLS,
                SceneRecord.class,
                userId,
                sceneCode,
                enabled,
                now,
                now);
    }

    public record SceneRecord(
            long userId, String sceneCode, boolean enabled, Instant createdAt, Instant updatedAt) {}
}
