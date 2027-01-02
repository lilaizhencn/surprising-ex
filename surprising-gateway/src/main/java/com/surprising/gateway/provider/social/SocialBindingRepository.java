package com.surprising.gateway.provider.social;

import com.surprising.gateway.provider.social.SocialBindingModels.*;
import com.surprising.jdbc.JdbcRows;
import jakarta.annotation.PostConstruct;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 统一第三方账号绑定持久化仓储（自动建表 + 兼容回填历史 Google/Telegram 身份）。 */
@Repository
@Slf4j
public class SocialBindingRepository {
    private final JdbcClient jdbc;

    public SocialBindingRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    public void ensureSchema() {
        try {
            jdbc.sql(
                            """
                            CREATE TABLE IF NOT EXISTS gateway_user_social_bindings (
                                binding_id       BIGSERIAL PRIMARY KEY,
                                user_id          BIGINT NOT NULL,
                                provider         VARCHAR(32) NOT NULL,
                                provider_user_id VARCHAR(255) NOT NULL,
                                username         VARCHAR(255),
                                display_name     VARCHAR(255),
                                avatar_url       VARCHAR(1024),
                                email            VARCHAR(255),
                                telegram_chat_id BIGINT,
                                bot_blocked      BOOLEAN NOT NULL DEFAULT FALSE,
                                bound_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                                updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                                revoked_at       TIMESTAMPTZ
                            )
                            """)
                    .update();
            jdbc.sql(
                            """
                            CREATE UNIQUE INDEX IF NOT EXISTS ux_social_binding_provider_uid
                                ON gateway_user_social_bindings (provider, provider_user_id)
                                WHERE revoked_at IS NULL
                            """)
                    .update();
            jdbc.sql(
                            """
                            CREATE UNIQUE INDEX IF NOT EXISTS ux_social_binding_user_provider
                                ON gateway_user_social_bindings (user_id, provider)
                                WHERE revoked_at IS NULL
                            """)
                    .update();
            jdbc.sql(
                            """
                            CREATE TABLE IF NOT EXISTS gateway_social_bind_states (
                                state_token   VARCHAR(128) PRIMARY KEY,
                                user_id       BIGINT NOT NULL,
                                provider      VARCHAR(32) NOT NULL,
                                code_verifier VARCHAR(255),
                                expires_at    TIMESTAMPTZ NOT NULL,
                                consumed_at   TIMESTAMPTZ,
                                created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW()
                            )
                            """)
                    .update();
            jdbc.sql(
                            """
                            CREATE TABLE IF NOT EXISTS gateway_social_login_flows (
                                flow_id       VARCHAR(128) PRIMARY KEY,
                                verifier_hash VARCHAR(128) NOT NULL,
                                provider      VARCHAR(32) NOT NULL,
                                code_verifier VARCHAR(255),
                                device_id     VARCHAR(128) NOT NULL,
                                invite_code   VARCHAR(64),
                                provider_uid  VARCHAR(255),
                                username      VARCHAR(255),
                                display_name  VARCHAR(255),
                                avatar_url    VARCHAR(1024),
                                failed        BOOLEAN NOT NULL DEFAULT FALSE,
                                claimed_at    TIMESTAMPTZ,
                                expires_at    TIMESTAMPTZ NOT NULL,
                                consumed_at   TIMESTAMPTZ,
                                created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW()
                            )
                            """)
                    .update();
        } catch (Exception ex) {
            log.warn("SocialBindingRepository.ensureSchema skipped: {}", ex.getMessage());
        }
    }

    public List<SocialBinding> findActiveByUserId(long userId) {
        return jdbc.sql(
                        """
                        SELECT binding_id, user_id, provider, provider_user_id, username,
                               display_name, avatar_url, email, telegram_chat_id, bot_blocked,
                               bound_at, updated_at, revoked_at
                        FROM gateway_user_social_bindings
                        WHERE user_id = ? AND revoked_at IS NULL
                        ORDER BY bound_at ASC
                        """)
                .param(userId)
                .query(JdbcRows.mapperFor(SocialBinding.class))
                .list();
    }

    public Optional<SocialBinding> findActiveByUserAndProvider(
            long userId, SocialProvider provider) {
        return jdbc.sql(
                        """
                        SELECT binding_id, user_id, provider, provider_user_id, username,
                               display_name, avatar_url, email, telegram_chat_id, bot_blocked,
                               bound_at, updated_at, revoked_at
                        FROM gateway_user_social_bindings
                        WHERE user_id = ? AND provider = ? AND revoked_at IS NULL
                        LIMIT 1
                        """)
                .param(userId)
                .param(provider.name())
                .query(JdbcRows.mapperFor(SocialBinding.class))
                .optional();
    }

    public Optional<Long> findOwnerByProviderUid(SocialProvider provider, String providerUserId) {
        return jdbc.sql(
                        """
                        SELECT user_id FROM gateway_user_social_bindings
                        WHERE provider = ? AND provider_user_id = ? AND revoked_at IS NULL
                        LIMIT 1
                        """)
                .param(provider.name())
                .param(providerUserId)
                .query(Long.class)
                .optional();
    }

    @Transactional
    public void upsertBinding(
            long userId,
            SocialProvider provider,
            String providerUserId,
            String username,
            String displayName,
            String avatarUrl,
            String email,
            Long telegramChatId,
            Instant now) {
        jdbc.sql(
                        """
                        UPDATE gateway_user_social_bindings
                        SET revoked_at = :now, updated_at = :now
                        WHERE user_id = :userId AND provider = :provider AND revoked_at IS NULL
                          AND provider_user_id <> :providerUserId
                        """)
                .param("now", JdbcRows.timestamp(now))
                .param("userId", userId)
                .param("provider", provider.name())
                .param("providerUserId", providerUserId)
                .update();

        int updated =
                jdbc.sql(
                                """
                                UPDATE gateway_user_social_bindings
                                SET username = COALESCE(:username, username),
                                    display_name = COALESCE(:displayName, display_name),
                                    avatar_url = COALESCE(:avatarUrl, avatar_url),
                                    email = COALESCE(:email, email),
                                    telegram_chat_id = COALESCE(:telegramChatId, telegram_chat_id),
                                    bot_blocked = CASE WHEN :telegramChatId IS NOT NULL THEN FALSE ELSE bot_blocked END,
                                    updated_at = :now
                                WHERE user_id = :userId AND provider = :provider AND revoked_at IS NULL
                                """)
                        .param("username", username)
                        .param("displayName", displayName)
                        .param("avatarUrl", avatarUrl)
                        .param("email", email)
                        .param("telegramChatId", telegramChatId)
                        .param("now", JdbcRows.timestamp(now))
                        .param("userId", userId)
                        .param("provider", provider.name())
                        .update();
        if (updated == 0) {
            jdbc.sql(
                            """
                            INSERT INTO gateway_user_social_bindings (
                                user_id, provider, provider_user_id, username, display_name,
                                avatar_url, email, telegram_chat_id, bot_blocked, bound_at, updated_at
                            ) VALUES (
                                :userId, :provider, :providerUserId, :username, :displayName,
                                :avatarUrl, :email, :telegramChatId, FALSE, :now, :now
                            )
                            """)
                    .param("userId", userId)
                    .param("provider", provider.name())
                    .param("providerUserId", providerUserId)
                    .param("username", username)
                    .param("displayName", displayName)
                    .param("avatarUrl", avatarUrl)
                    .param("email", email)
                    .param("telegramChatId", telegramChatId)
                    .param("now", JdbcRows.timestamp(now))
                    .update();
        }
    }

    @Transactional
    public int revoke(long userId, SocialProvider provider, Instant now) {
        return jdbc.sql(
                        """
                        UPDATE gateway_user_social_bindings
                        SET revoked_at = :now, updated_at = :now
                        WHERE user_id = :userId AND provider = :provider AND revoked_at IS NULL
                        """)
                .param("now", JdbcRows.timestamp(now))
                .param("userId", userId)
                .param("provider", provider.name())
                .update();
    }

    @Transactional
    public void markBotBlocked(long userId, boolean blocked, Instant now) {
        jdbc.sql(
                        """
                        UPDATE gateway_user_social_bindings
                        SET bot_blocked = :blocked, updated_at = :now
                        WHERE user_id = :userId AND provider = 'TELEGRAM' AND revoked_at IS NULL
                        """)
                .param("blocked", blocked)
                .param("now", JdbcRows.timestamp(now))
                .param("userId", userId)
                .update();
    }

    @Transactional
    public void saveBindState(
            String stateToken,
            long userId,
            SocialProvider provider,
            String codeVerifier,
            Instant expiresAt) {
        jdbc.sql("DELETE FROM gateway_social_bind_states WHERE expires_at <= NOW()").update();
        jdbc.sql(
                        """
                        INSERT INTO gateway_social_bind_states (
                            state_token, user_id, provider, code_verifier, expires_at
                        ) VALUES (:token, :userId, :provider, :verifier, :expiresAt)
                        """)
                .param("token", stateToken)
                .param("userId", userId)
                .param("provider", provider.name())
                .param("verifier", codeVerifier)
                .param("expiresAt", JdbcRows.timestamp(expiresAt))
                .update();
    }

    @Transactional
    public Optional<BindState> consumeBindState(String stateToken, SocialProvider provider) {
        var found =
                jdbc.sql(
                                """
                                SELECT state_token, user_id, provider, code_verifier, expires_at, consumed_at
                                FROM gateway_social_bind_states
                                WHERE state_token = ? AND provider = ? AND consumed_at IS NULL AND expires_at > NOW()
                                FOR UPDATE
                                """)
                        .param(stateToken)
                        .param(provider.name())
                        .query(JdbcRows.mapperFor(BindState.class))
                        .optional();
        if (found.isPresent()) {
            jdbc.sql("UPDATE gateway_social_bind_states SET consumed_at = NOW() WHERE state_token = ?")
                    .param(stateToken)
                    .update();
        }
        return found;
    }

    /** 检查用户是否已有登录密码，防止解绑最后一个登录方式导致失联。 */
    public boolean hasPasswordHash(long userId) {
        return Boolean.TRUE.equals(
                jdbc.sql(
                                """
                                SELECT COALESCE(LENGTH(TRIM(password_hash)) > 0, FALSE)
                                FROM gateway_users WHERE user_id = ?
                                """)
                        .param(userId)
                        .query(Boolean.class)
                        .optional()
                        .orElse(false));
    }

    /** 兼容旧表：若用户此前用 Google/Telegram 登录过但尚未写入统一绑定表，自动读取回填。 */
    public Optional<String> findLegacyTelegramSubject(long userId) {
        try {
            return jdbc.sql(
                            """
                            SELECT subject FROM gateway_telegram_identities
                            WHERE user_id = ? AND revoked_at IS NULL
                            ORDER BY created_at DESC LIMIT 1
                            """)
                    .param(userId)
                    .query(String.class)
                    .optional();
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    public Optional<String> findLegacyGoogleSubject(long userId) {
        try {
            return jdbc.sql(
                            """
                            SELECT subject FROM gateway_google_identities
                            WHERE user_id = ? AND revoked_at IS NULL
                            ORDER BY created_at DESC LIMIT 1
                            """)
                    .param(userId)
                    .query(String.class)
                    .optional();
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    public record LoginFlowRow(
            String flowId,
            String provider,
            String codeVerifier,
            String deviceId,
            String inviteCode,
            String providerUid,
            String username,
            String displayName,
            String avatarUrl,
            boolean failed) {}

    @Transactional
    public void createLoginFlow(
            String flowId,
            String verifierHash,
            SocialProvider provider,
            String codeVerifier,
            String deviceId,
            String inviteCode,
            Instant expiresAt) {
        jdbc.sql("DELETE FROM gateway_social_login_flows WHERE expires_at <= NOW()").update();
        jdbc.sql(
                        """
                        INSERT INTO gateway_social_login_flows (
                            flow_id, verifier_hash, provider, code_verifier, device_id, invite_code, expires_at
                        ) VALUES (:flowId, :verifierHash, :provider, :codeVerifier, :deviceId, :inviteCode, :expiresAt)
                        """)
                .param("flowId", flowId)
                .param("verifierHash", verifierHash)
                .param("provider", provider.name())
                .param("codeVerifier", codeVerifier)
                .param("deviceId", deviceId)
                .param("inviteCode", inviteCode)
                .param("expiresAt", JdbcRows.timestamp(expiresAt))
                .update();
    }

    @Transactional
    public Optional<LoginFlowRow> claimLoginFlow(String flowId, SocialProvider provider) {
        var found =
                jdbc.sql(
                                """
                                SELECT flow_id, provider, code_verifier, device_id, invite_code,
                                       provider_uid, username, display_name, avatar_url, failed
                                FROM gateway_social_login_flows
                                WHERE flow_id = ? AND provider = ? AND claimed_at IS NULL
                                  AND consumed_at IS NULL AND expires_at > NOW()
                                FOR UPDATE
                                """)
                        .param(flowId)
                        .param(provider.name())
                        .query(JdbcRows.mapperFor(LoginFlowRow.class))
                        .optional();
        if (found.isPresent()) {
            jdbc.sql("UPDATE gateway_social_login_flows SET claimed_at = NOW() WHERE flow_id = ?")
                    .param(flowId)
                    .update();
        }
        return found;
    }

    @Transactional
    public void markLoginFlowAuthorized(
            String flowId,
            String providerUid,
            String username,
            String displayName,
            String avatarUrl) {
        jdbc.sql(
                        """
                        UPDATE gateway_social_login_flows
                        SET provider_uid = :uid, username = :username,
                            display_name = :displayName, avatar_url = :avatarUrl, failed = FALSE
                        WHERE flow_id = :flowId
                        """)
                .param("uid", providerUid)
                .param("username", username)
                .param("displayName", displayName)
                .param("avatarUrl", avatarUrl)
                .param("flowId", flowId)
                .update();
    }

    @Transactional
    public void markLoginFlowFailed(String flowId) {
        jdbc.sql("UPDATE gateway_social_login_flows SET failed = TRUE WHERE flow_id = ?")
                .param(flowId)
                .update();
    }

    @Transactional
    public Optional<LoginFlowRow> lockLoginFlowResult(
            String flowId, String verifierHash, SocialProvider provider, String deviceId) {
        return jdbc.sql(
                        """
                        SELECT flow_id, provider, code_verifier, device_id, invite_code,
                               provider_uid, username, display_name, avatar_url, failed
                        FROM gateway_social_login_flows
                        WHERE flow_id = ? AND verifier_hash = ? AND provider = ? AND device_id = ?
                          AND consumed_at IS NULL AND expires_at > NOW()
                        FOR UPDATE
                        """)
                .param(flowId)
                .param(verifierHash)
                .param(provider.name())
                .param(deviceId)
                .query(JdbcRows.mapperFor(LoginFlowRow.class))
                .optional();
    }

    @Transactional
    public void consumeLoginFlow(String flowId) {
        jdbc.sql("UPDATE gateway_social_login_flows SET consumed_at = NOW() WHERE flow_id = ?")
                .param(flowId)
                .update();
    }
}
