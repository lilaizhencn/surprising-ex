package com.surprising.gateway.provider.auth;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.surprising.gateway.provider.auth.client.TelegramOidcClient;
import com.surprising.gateway.provider.auth.model.AuthModels.AuthenticatedUser;
import com.surprising.gateway.provider.auth.model.LoginVerificationModels;
import com.surprising.gateway.provider.auth.model.TelegramLoginRows;
import com.surprising.gateway.provider.auth.repository.GatewayUserRepository;
import com.surprising.gateway.provider.auth.repository.TelegramLoginFlowRepository;
import com.surprising.gateway.provider.auth.service.AuthPersistenceService;
import com.surprising.gateway.provider.auth.service.AuthService;
import com.surprising.gateway.provider.auth.service.TelegramIdentityBinder;
import com.surprising.gateway.provider.auth.service.TelegramIdentityService;
import com.surprising.gateway.provider.auth.service.TelegramLoginService;
import com.surprising.gateway.provider.auth.state.AuthStateFixture;
import com.surprising.gateway.provider.auth.support.AuthClientMetadataBinding;
import com.surprising.gateway.provider.config.GatewayProperties;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class TelegramLoginServiceTest {
    TelegramLoginFlowRepository repository = mock(TelegramLoginFlowRepository.class);
    com.surprising.gateway.provider.auth.repository.TelegramIdentityRepository identities =
            mock(com.surprising.gateway.provider.auth.repository.TelegramIdentityRepository.class);
    GatewayUserRepository userRows = mock(GatewayUserRepository.class);
    TelegramOidcClient oidc = mock(TelegramOidcClient.class);
    AuthPersistenceService users = mock(AuthPersistenceService.class);
    AuthService auth = mock(AuthService.class);
    AuthStateFixture authState = new AuthStateFixture();
    TelegramIdentityService identityService =
            new TelegramIdentityService(
                    authState.state,
                    new TelegramIdentityBinder(
                            identities,
                            users,
                            userRows,
                            authState.state,
                            mock(com.surprising.gateway.provider.auth.state.AuthStateSync.class)));
    TelegramLoginService service =
            new TelegramLoginService(repository, identityService, userRows, oidc, auth);
    String state = "s".repeat(43), verifier = "v".repeat(43);
    com.surprising.gateway.provider.auth.model.AuthModels.AuthClientMetadata http =
            new AuthClientMetadataBinding(
                            new GatewayProperties(),
                            org.mockito.Mockito.mock(
                                    com.surprising.gateway.provider.service.GatewayRequestLimits
                                            .class),
                            org.mockito.Mockito.mock(
                                    com.surprising.gateway.provider.support
                                            .GatewayLimitRequestBinding.class))
                    .bind(new MockHttpServletRequest());

    @Test
    void startUsesIndependentRandomSecretsAndHashesBearerVerifier() {
        when(oidc.enabled()).thenReturn(true);
        var started = service.start("device-1", false);
        assertThat(started.flowId()).hasSize(43).isNotEqualTo(started.verifier());
        assertThat(started.expiresAt())
                .isAfter(Instant.now())
                .isBefore(Instant.now().plusSeconds(301));
        verify(repository)
                .create(
                        eq(TelegramLoginService.hash(started.flowId())),
                        eq(TelegramLoginService.hash(started.verifier())),
                        anyString(),
                        anyString(),
                        eq("device-1"),
                        any(),
                        eq(false));
    }

    @Test
    void missingConfigurationAndInvalidInputCannotStartLogin() {
        assertThatThrownBy(() -> service.start("device", false))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.start("", false))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(repository);
    }

    @Test
    void pendingAuthorizationCannotCreateUserOrSession() {
        when(repository.lockResult(any(), any(), any(), any()))
                .thenReturn(Optional.of(new TelegramLoginRows.Result(null, null, false)));
        assertThat(service.complete(state, verifier, "device", http)).isNull();
        verifyNoInteractions(users, auth);
    }

    @Test
    void wrongVerifierDeviceOrExpiredFlowCannotLogin() {
        assertThatThrownBy(() -> service.complete(state, verifier, "device", http))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(users, auth);
    }

    @Test
    void registersWithoutPasswordAndReturnsExistingMfaChallenge() {
        when(repository.lockResult(any(), any(), any(), any()))
                .thenReturn(Optional.of(new TelegramLoginRows.Result("123", "小李", false)));
        when(identities.find("123")).thenReturn(Optional.empty());
        when(users.createUser(isNull(), isNull(), isNull(), any()))
                .thenReturn(
                        new AuthenticatedUser(
                                7, null, null, "NORMAL", List.of("USER"), Instant.now()));
        var challenge =
                new LoginVerificationModels.ChallengeResponse(
                        true,
                        "challenge",
                        Instant.now().plusSeconds(300),
                        List.of(new LoginVerificationModels.Method("TOTP", null)),
                        false);
        when(auth.loginTelegram(7, http)).thenReturn(challenge);
        assertThat(service.complete(state, verifier, "device", http)).isSameAs(challenge);
        verify(identities).bind(eq("123"), eq(7L), any());
        verify(users).ensureDefaultRole(eq(7L), any());
        verify(userRows).updateNickname(eq(7L), eq("小李"), any());
        verify(repository).consume(TelegramLoginService.hash(state));
    }

    @Test
    void repeatLoginUsesSubjectEvenWhenNicknameChanges() {
        authState.state.putUser(
                new com.surprising.gateway.provider.auth.state.UserState(
                        7,
                        "telegram",
                        null,
                        null,
                        Instant.EPOCH,
                        "NORMAL",
                        List.of("USER"),
                        List.of(),
                        java.util.Set.of(),
                        java.util.Set.of(),
                        false,
                        true));
        when(repository.lockResult(any(), any(), any(), any()))
                .thenReturn(Optional.of(new TelegramLoginRows.Result("123", "新的昵称", false)));
        when(identities.find("123")).thenReturn(Optional.of(7L));
        when(userRows.find(7))
                .thenReturn(
                        Optional.of(
                                new GatewayUserRepository.UserRecord(
                                        7, null, null, "NORMAL", Instant.EPOCH)));
        service.complete(state, verifier, "device", http);
        service.complete(state, verifier, "device", http);
        verify(identities, times(1)).find("123");
        verifyNoInteractions(users);
        verify(userRows, times(2)).updateNickname(eq(7L), eq("新的昵称"), any());
        verify(auth, times(2)).loginTelegram(7, http);
    }

    @Test
    void duplicateCallbackCannotExchangeAuthorizationCode() {
        assertThatThrownBy(() -> service.callback(state, "code", null))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(oidc);
    }

    @Test
    void providerRejectionFailsFlowWithoutTrustingClaims() {
        when(repository.claimCallback(any(), any()))
                .thenReturn(Optional.of(new TelegramLoginRows.Flow("nonce", "pkce", false)));
        assertThat(service.callback(state, null, "access_denied").success()).isFalse();
        verify(repository).failed(TelegramLoginService.hash(state));
        verifyNoInteractions(oidc);
    }

    @Test
    void forgedIdentityFailsFlowWithoutCreatingUser() {
        when(repository.claimCallback(any(), any()))
                .thenReturn(Optional.of(new TelegramLoginRows.Flow("nonce", "pkce", false)));
        when(oidc.exchange("code", "pkce", "nonce"))
                .thenThrow(new IllegalArgumentException("forged"));
        assertThat(service.callback(state, "code", null).success()).isFalse();
        verify(repository).failed(TelegramLoginService.hash(state));
        verifyNoInteractions(users, auth);
    }

    @Test
    void claimedMobileFlowReturnsOnlyItsValidatedPublicStateEvenOnDenial() {
        when(repository.claimCallback(any(), any()))
                .thenReturn(Optional.of(new TelegramLoginRows.Flow("nonce", "pkce", true)));
        var result = service.callback(state, null, "access_denied");
        assertThat(result.success()).isFalse();
        assertThat(result.returnUrl()).isEqualTo("surprising://auth/telegram?flowId=" + state);
        assertThatThrownBy(() -> service.callback("\"><script>", "code", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void mobileStartPersistsTheReturnModeWithoutChangingOidcSecurity() {
        when(oidc.enabled()).thenReturn(true);
        var result = service.start("device", true);
        verify(repository)
                .create(
                        eq(TelegramLoginService.hash(result.flowId())),
                        eq(TelegramLoginService.hash(result.verifier())),
                        anyString(),
                        anyString(),
                        eq("device"),
                        any(),
                        eq(true));
        verify(oidc).authorizationUrl(eq(result.flowId()), anyString(), anyString());
    }
}
