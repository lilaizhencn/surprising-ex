package com.surprising.gateway.provider.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.surprising.gateway.provider.auth.model.AuthModels.AuthenticatedUser;
import com.surprising.gateway.provider.auth.repository.GatewayUserMfaRepository;
import com.surprising.gateway.provider.auth.repository.GatewayUserRepository;
import com.surprising.gateway.provider.auth.repository.GatewayUserSecuritySceneRepository;
import com.surprising.gateway.provider.auth.service.AuthPersistenceService;
import com.surprising.gateway.provider.auth.service.PasswordHasher;
import com.surprising.gateway.provider.auth.service.TotpService;
import com.surprising.gateway.provider.auth.service.UserSecurityService;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class UserSecurityServiceTest {

    private final AuthPersistenceService persistence = mock(AuthPersistenceService.class);
    private final GatewayUserSecuritySceneRepository sceneRepository =
            mock(GatewayUserSecuritySceneRepository.class);
    private final TotpService totpService = mock(TotpService.class);
    private final PasswordHasher passwordHasher = mock(PasswordHasher.class);
    private final UserSecurityService service =
            new UserSecurityService(persistence, sceneRepository, totpService, passwordHasher);

    @Test
    void sensitiveScenesDefaultToEnabledExceptTransfers() {
        when(sceneRepository.find(42L)).thenReturn(List.of());

        var scenes = service.scenes(42L);

        assertThat(scenes)
                .filteredOn(scene -> scene.sceneCode().equals("WITHDRAWAL"))
                .singleElement()
                .extracting(UserSecurityService.Scene::enabled)
                .isEqualTo(true);
        assertThat(scenes)
                .filteredOn(scene -> scene.sceneCode().equals("TRANSFER"))
                .singleElement()
                .extracting(UserSecurityService.Scene::enabled)
                .isEqualTo(false);
    }

    @Test
    void disablingSceneRequiresEnabledTotp() {
        Instant now = Instant.parse("2026-08-04T00:00:00Z");
        when(sceneRepository.findOne(42L, "WITHDRAWAL"))
                .thenReturn(
                        Optional.of(
                                new GatewayUserSecuritySceneRepository.SceneRecord(
                                        42L, "WITHDRAWAL", true, now, now)));
        when(persistence.mfaCredential(42L))
                .thenReturn(
                        Optional.of(
                                new GatewayUserMfaRepository.MfaCredential(
                                        42L, "ciphertext", true, now, now, now)));
        when(totpService.decryptSecret("ciphertext")).thenReturn("SECRET");
        when(totpService.verify(eq("SECRET"), eq("000000"), any())).thenReturn(false);

        assertThatThrownBy(() -> service.updateScene(42L, "WITHDRAWAL", false, "000000"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("withdrawal security scene cannot be disabled");
    }

    @Test
    void validatesCurrentPasswordAndRevokesRefreshSessionsAfterUpdate() {
        Instant now = Instant.parse("2026-08-04T00:00:00Z");
        when(persistence.credential(42L))
                .thenReturn(
                        Optional.of(
                                new GatewayUserRepository.UserCredential(
                                        42L,
                                        null,
                                        "user@example.com",
                                        null,
                                        "stored-hash",
                                        "NORMAL",
                                        now)));
        when(passwordHasher.matches("old-password", "stored-hash")).thenReturn(true);
        when(passwordHasher.hash("new-password")).thenReturn("new-hash");
        when(persistence.updatePasswordHash(eq(42L), eq("new-hash"), any())).thenReturn(1);

        service.requireCurrentPassword(42L, "old-password");
        service.updatePassword(42L, "new-password");

        verify(persistence).updatePasswordHash(eq(42L), eq("new-hash"), any());
        verify(persistence).revokeUserSessions(eq(42L), any());
    }

    private AuthenticatedUser user(Instant now) {
        return new AuthenticatedUser(42L, null, "user@example.com", "NORMAL", List.of("USER"), now);
    }
}
