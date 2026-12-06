package com.surprising.gateway.provider.auth.service;

import com.surprising.gateway.provider.auth.repository.*;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserSecurityService {
    private static final List<Scene> DEFAULT_SCENES =
            List.of(
                    new Scene("LOGIN", "登录", true),
                    new Scene("CHANGE_PASSWORD", "修改密码", true),
                    new Scene("SECURITY_SETTINGS", "安全设置", true),
                    new Scene("WITHDRAWAL", "提币", true),
                    new Scene("API_WITHDRAWAL", "API 提币", true),
                    new Scene("WHITELIST", "提币白名单", true),
                    new Scene("LARGE_TRANSFER", "大额划转", true),
                    new Scene("TRANSFER", "业务线划转", false));
    private static final Set<String> SCENE_CODES =
            DEFAULT_SCENES.stream().map(Scene::sceneCode).collect(Collectors.toUnmodifiableSet());
    private static final Set<String> MANDATORY_SCENES = Set.of("WITHDRAWAL", "API_WITHDRAWAL");
    private final AuthPersistenceService persistence;
    private final GatewayUserSecuritySceneRepository sceneRepository;
    private final TotpService totpService;
    private final PasswordHasher passwordHasher;

    public UserSecurityService(
            AuthPersistenceService persistence,
            GatewayUserSecuritySceneRepository sceneRepository,
            TotpService totpService,
            PasswordHasher passwordHasher) {
        this.persistence = persistence;
        this.sceneRepository = sceneRepository;
        this.totpService = totpService;
        this.passwordHasher = passwordHasher;
    }

    public UserMfaStatus status(long userId) {
        return persistence
                .mfaCredential(userId)
                .map(credential ->
                        new UserMfaStatus(
                                credential.enabled(),
                                credential.verifiedAt(),
                                persistence.withdrawalRestrictedUntil(userId).orElse(null)))
                .orElseGet(() ->
                        new UserMfaStatus(
                                false,
                                null,
                                persistence.withdrawalRestrictedUntil(userId).orElse(null)));
    }

    public List<Scene> scenes(long userId) {
        Map<String, GatewayUserSecuritySceneRepository.SceneRecord> configured =
                sceneRepository.find(userId).stream()
                        .collect(
                                Collectors.toMap(
                                        GatewayUserSecuritySceneRepository.SceneRecord::sceneCode,
                                        item -> item));
        return DEFAULT_SCENES.stream()
                .map(defaultScene ->
                        configured.containsKey(defaultScene.sceneCode())
                                ? new Scene(
                                        defaultScene.sceneCode(),
                                        defaultScene.label(),
                                        MANDATORY_SCENES.contains(defaultScene.sceneCode())
                                                || configured
                                                        .get(defaultScene.sceneCode())
                                                        .enabled())
                                : defaultScene)
                .toList();
    }

    public boolean isSceneEnabled(long userId, String sceneCode) {
        String normalized = normalizeScene(sceneCode);
        return scenes(userId).stream()
                .filter(scene -> scene.sceneCode().equals(normalized))
                .findFirst()
                .map(Scene::enabled)
                .orElseThrow(() -> new IllegalArgumentException("unsupported security scene"));
    }

    public void requireCurrentPassword(long userId, String currentPassword) {
        var credential =
                persistence
                        .credential(userId)
                        .orElseThrow(() -> new IllegalArgumentException("user not found"));
        Guards.rejectIf(
                !passwordHasher.matches(currentPassword, credential.passwordHash()),
                "current password is invalid");
    }

    @Transactional
    public void updatePassword(long userId, String newPassword) {
        Guards.rejectIf(
                newPassword == null || newPassword.length() < 8 || newPassword.length() > 128,
                "password length must be 8-128");
        Instant now = Instant.now();
        Guards.rejectIf(
                persistence.updatePasswordHash(userId, passwordHasher.hash(newPassword), now) != 1,
                "user not found");
        persistence.revokeUserSessions(userId, now);
    }

    @Transactional
    public Scene updateScene(
            long userId, String sceneCode, boolean enabled, String currentTotpCode) {
        String normalized = normalizeScene(sceneCode);
        Guards.rejectIf(
                !enabled && MANDATORY_SCENES.contains(normalized),
                "withdrawal security scene cannot be disabled");
        if (!enabled && status(userId).enabled()) {
            verifyCurrentTotp(userId, currentTotpCode);
        }
        GatewayUserSecuritySceneRepository.SceneRecord saved =
                sceneRepository.upsert(userId, normalized, enabled, Instant.now());
        return new Scene(normalized, label(normalized), saved.enabled());
    }

    private void verifyCurrentTotp(long userId, String code) {
        GatewayUserMfaRepository.MfaCredential credential =
                persistence
                        .mfaCredential(userId)
                        .orElseThrow(
                                () -> new IllegalArgumentException("mfa enrollment not found"));
        String secret = totpService.decryptSecret(credential.totpSecretCiphertext());
        Guards.rejectIf(!totpService.verify(secret, code, Instant.now()), "invalid totp code");
    }

    private String normalizeScene(String sceneCode) {
        String normalized = sceneCode == null ? "" : sceneCode.trim().toUpperCase();
        Guards.rejectIf(!SCENE_CODES.contains(normalized), "unsupported security scene");
        return normalized;
    }

    private String label(String sceneCode) {
        return DEFAULT_SCENES.stream()
                .filter(scene -> scene.sceneCode().equals(sceneCode))
                .map(Scene::label)
                .findFirst()
                .orElse(sceneCode);
    }

    public record UserMfaStatus(
            boolean enabled, Instant verifiedAt, Instant withdrawalsRestrictedUntil) {}

    public record Scene(String sceneCode, String label, boolean enabled) {}
}
