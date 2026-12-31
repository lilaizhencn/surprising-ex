package com.surprising.gateway.provider.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.model.LoginVerificationModels;
import com.surprising.gateway.provider.auth.repository.GatewayUserAccessBlockRepository;
import com.surprising.gateway.provider.auth.repository.GatewayUserRepository;
import com.surprising.gateway.provider.auth.service.AuthPersistenceService;
import com.surprising.gateway.provider.auth.service.AuthService;
import com.surprising.gateway.provider.auth.service.EmailVerificationService;
import com.surprising.gateway.provider.auth.service.JwtTokenService;
import com.surprising.gateway.provider.auth.service.LoginVerificationService;
import com.surprising.gateway.provider.auth.service.PasswordHasher;
import com.surprising.gateway.provider.auth.service.TotpService;
import com.surprising.gateway.provider.auth.support.AuthClientMetadataBinding;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.trading.api.utils.AdminCursorPage;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class AuthServiceTest {

    private final AuthPersistenceService repository = mock(AuthPersistenceService.class);
    private final PasswordHasher passwordHasher = mock(PasswordHasher.class);
    private final JwtTokenService jwtTokenService = mock(JwtTokenService.class);
    private final TotpService totpService = mock(TotpService.class);
    private final EmailVerificationService emailVerificationService =
            mock(EmailVerificationService.class);
    private final LoginVerificationService loginVerification = mock(LoginVerificationService.class);
    private final GatewayUserAccessBlockRepository accessBlocks =
            mock(GatewayUserAccessBlockRepository.class);
    private final com.surprising.gateway.provider.legal.service.LegalConsentService legal =
            mock(com.surprising.gateway.provider.legal.service.LegalConsentService.class);
    private final com.surprising.affiliate.service.AffiliateService affiliate =
            mock(com.surprising.affiliate.service.AffiliateService.class);
    private final com.surprising.gateway.provider.auth.state.AuthStateFixture fixture =
            new com.surprising.gateway.provider.auth.state.AuthStateFixture();
    private final AuthService service =
            new AuthService(
                    new GatewayProperties(),
                    repository,
                    passwordHasher,
                    jwtTokenService,
                    emailVerificationService,
                    loginVerification,
                    accessBlocks,
                    new AuthClientMetadataBinding(
                            new GatewayProperties(),
                            org.mockito.Mockito.mock(
                                    com.surprising.gateway.provider.service.GatewayRequestLimits
                                            .class),
                            org.mockito.Mockito.mock(
                                    com.surprising.gateway.provider.support
                                            .GatewayLimitRequestBinding.class)),
                    affiliate,
                    legal,
                    fixture.state,
                    org.mockito.Mockito.mock(
                            com.surprising.gateway.provider.auth.state.AuthStateSync.class));

    @Test
    void registrationWithoutCurrentAcknowledgementsHasNoAccountOrReferralSideEffects() {
        org.mockito.Mockito.doThrow(
                        new com.surprising.gateway.provider.legal.exception.LegalProblem(
                                com.surprising.gateway.provider.legal.exception.LegalProblem.Kind
                                        .CONSENT_REQUIRED,
                                "review required"))
                .when(legal)
                .validateRegistration(any());
        var metadata =
                new com.surprising.gateway.provider.auth.model.AuthModels.AuthClientMetadata(
                        null, "127.0.0.1", null, List.of(), false);
        assertThatThrownBy(() ->
                        service.register(
                                new RegisterRequest(null, "StrongPassword1!", "user@example.com"),
                                metadata))
                .isInstanceOf(com.surprising.gateway.provider.legal.exception.LegalProblem.class);
        verifyNoInteractions(
                repository, passwordHasher, jwtTokenService, emailVerificationService, affiliate);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"USER,false", "USER,true", "ADMIN,false"})
    void missingAcknowledgementsCannotIssueTokensEvenWithAnAdminClientHeader(
            String role, boolean administrativeClient) {
        var user = new AuthenticatedUser(42, "user", null, "NORMAL", List.of(role), Instant.now());
        when(repository.user(42)).thenReturn(Optional.of(user));
        when(repository.credential(42))
                .thenReturn(
                        Optional.of(
                                new GatewayUserRepository.UserCredential(
                                        42, "user", null, null, "NORMAL", Instant.now())));
        org.mockito.Mockito.doThrow(
                        new com.surprising.gateway.provider.legal.exception.LegalProblem(
                                com.surprising.gateway.provider.legal.exception.LegalProblem.Kind
                                        .CONSENT_REQUIRED,
                                "review required"))
                .when(legal)
                .recordAndRequire(eq(42L), any(), any());
        var metadata =
                new com.surprising.gateway.provider.auth.model.AuthModels.AuthClientMetadata(
                        null, "127.0.0.1", null, List.of(), administrativeClient);
        assertThatThrownBy(() -> service.loginTelegram(42, metadata))
                .isInstanceOf(com.surprising.gateway.provider.legal.exception.LegalProblem.class);
        verify(repository, org.mockito.Mockito.never())
                .createSession(anyLong(), any(), any(), any(), any(), any());
        verifyNoInteractions(jwtTokenService);
    }

    @Test
    void privilegedConsoleLoginCanManageLegalDocumentsBeforeConsumerPublication() {
        var user =
                new AuthenticatedUser(42, "admin", null, "NORMAL", List.of("ADMIN"), Instant.now());
        when(repository.user(42)).thenReturn(Optional.of(user));
        when(repository.credential(42))
                .thenReturn(
                        Optional.of(
                                new GatewayUserRepository.UserCredential(
                                        42, "admin", null, null, "NORMAL", Instant.now())));
        var metadata =
                new com.surprising.gateway.provider.auth.model.AuthModels.AuthClientMetadata(
                        null, "127.0.0.1", null, List.of(), true);
        service.loginTelegram(42, metadata);
        verifyNoInteractions(legal);
        verify(repository).createSession(eq(42L), any(), any(), any(), any(), any());
    }

    @Test
    void telegramLoginKeepsMfaRequiredForPasswordlessAccount() {
        var user =
                new AuthenticatedUser(
                        42, null, null, "NORMAL", List.of("USER"), Instant.now(), "小李");
        when(repository.user(42)).thenReturn(Optional.of(user));
        when(repository.credential(42))
                .thenReturn(
                        Optional.of(
                                new GatewayUserRepository.UserCredential(
                                        42, null, null, null, "NORMAL", Instant.now())));
        var challenge =
                new LoginVerificationModels.ChallengeResponse(
                        true,
                        "challenge",
                        Instant.now().plusSeconds(300),
                        List.of(new LoginVerificationModels.Method("TOTP", null)),
                        false);
        when(loginVerification.begin(eq(42L), org.mockito.ArgumentMatchers.isNull(), any()))
                .thenReturn(challenge);
        assertThat(
                        service.loginTelegram(
                                42,
                                new AuthClientMetadataBinding(
                                                new GatewayProperties(),
                                                org.mockito.Mockito.mock(
                                                        com.surprising.gateway.provider.service
                                                                .GatewayRequestLimits.class),
                                                org.mockito.Mockito.mock(
                                                        com.surprising.gateway.provider.support
                                                                .GatewayLimitRequestBinding.class))
                                        .bind(new MockHttpServletRequest())))
                .isSameAs(challenge);
        verifyNoInteractions(passwordHasher, jwtTokenService);
    }

    @Test
    void frozenTelegramAccountCannotLogin() {
        when(repository.user(42))
                .thenReturn(
                        Optional.of(
                                new AuthenticatedUser(
                                        42,
                                        null,
                                        null,
                                        "FROZEN",
                                        List.of("USER"),
                                        Instant.now(),
                                        "小李")));
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        service.loginTelegram(
                                42,
                                new AuthClientMetadataBinding(
                                                new GatewayProperties(),
                                                org.mockito.Mockito.mock(
                                                        com.surprising.gateway.provider.service
                                                                .GatewayRequestLimits.class),
                                                org.mockito.Mockito.mock(
                                                        com.surprising.gateway.provider.support
                                                                .GatewayLimitRequestBinding.class))
                                        .bind(new MockHttpServletRequest())))
                .isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(loginVerification, jwtTokenService);
    }

    @Test
    void blockedIpCannotUseApiKeyAccess() {
        fixture.state.putUser(
                com.surprising.gateway.provider.auth.state.AuthStateFixture.userWithBlockedIps(
                        42L, java.util.Set.of("203.0.113.7")));

        assertThatThrownBy(() -> service.requireIpAccessAllowed(42L, "203.0.113.7"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("blocked");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "FROZEN,READ",
        "TRADE_DISABLED,TRADE",
        "WITHDRAW_DISABLED,WITHDRAW"
    })
    void apiKeyAccessHonorsAuthoritativeAccountRestrictions(String status, String permission) {
        fixture.state.putUser(
                com.surprising.gateway.provider.auth.state.AuthStateFixture.user(
                        42L, status, List.of("USER"), List.of()));
        assertThatThrownBy(() -> service.requireApiKeyAccess(42L, "203.0.113.7", permission))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void frozenSubAccountApiKeyCannotTradeOrTransfer() {
        fixture.state.putUser(
                com.surprising.gateway.provider.auth.state.AuthStateFixture.subUser(
                        42L, "NORMAL", "FROZEN", "TRADE_SPOT"));
        assertThatThrownBy(() -> service.requireApiKeyAccess(42L, "203.0.113.7", "READ"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sub-account is not active");
        assertThatThrownBy(() -> service.requireApiKeyAccess(42L, "203.0.113.7", "TRADE"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sub-account is not active");
        assertThatThrownBy(() -> service.requireApiKeyAccess(42L, "203.0.113.7", "WITHDRAW"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sub-account is not active");
        assertThatThrownBy(() -> service.requireSubAccountWrite(42L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sub-account is not active");
    }

    @Test
    void readOnlySubAccountApiKeyCannotEscalateToTradeOrWithdraw() {
        fixture.state.putUser(
                com.surprising.gateway.provider.auth.state.AuthStateFixture.subUser(
                        42L, "NORMAL", "ACTIVE", "READONLY"));
        service.requireApiKeyAccess(42L, "203.0.113.7", "READ");
        assertThatThrownBy(() -> service.requireApiKeyAccess(42L, "203.0.113.7", "TRADE"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("read-only");
        assertThatThrownBy(() -> service.requireApiKeyAccess(42L, "203.0.113.7", "WITHDRAW"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("read-only");
    }

    @Test
    void adminSessionsReturnsRepositoryRows() {
        Instant now = Instant.parse("2026-07-02T00:00:00Z");
        when(jwtTokenService.verifySessionToken("admin-token"))
                .thenReturn(loggedIn(7L, "admin", List.of("ADMIN"), now.plusSeconds(60)));
        when(repository.user(7L)).thenReturn(Optional.of(admin(now)));
        AdminSessionResponse session =
                new AdminSessionResponse(
                        88L, 42L, true, now.plusSeconds(3600), null, "ua", "127.0.0.1", now, now);
        when(repository.sessionsPage(
                        42L, true, new AuthPageQuery(100, null, AuthPageQuery.Order.CREATED_DESC)))
                .thenReturn(
                        new AdminCursorPage.CursorPage<>(
                                List.of(session), null, false, "createdAt.desc", 100));

        var adminService =
                new com.surprising.gateway.provider.auth.service.AdminAuthService(
                        service.properties(), repository, service);
        var response =
                adminService.adminSessions(
                        "Bearer admin-token",
                        42L,
                        true,
                        new AuthPageQuery(100, null, AuthPageQuery.Order.CREATED_DESC));

        assertThat(response.count()).isEqualTo(1);
        assertThat(response.sessions()).containsExactly(session);
    }

    @Test
    void adminSessionsWithCursorReturnsRepositoryPage() {
        Instant now = Instant.parse("2026-07-02T00:00:00Z");
        when(jwtTokenService.verifySessionToken("admin-token"))
                .thenReturn(loggedIn(7L, "admin", List.of("ADMIN"), now.plusSeconds(60)));
        when(repository.user(7L)).thenReturn(Optional.of(admin(now)));
        AdminSessionResponse session =
                new AdminSessionResponse(
                        88L, 42L, true, now.plusSeconds(3600), null, "ua", "127.0.0.1", now, now);
        when(repository.sessionsPage(
                        42L,
                        true,
                        new AuthPageQuery(
                                25,
                                new AdminCursorPage.Cursor(
                                        Instant.parse("2026-07-02T00:00:00Z"), 7L),
                                AuthPageQuery.Order.CREATED_ASC)))
                .thenReturn(
                        new AdminCursorPage.CursorPage<>(
                                List.of(session), "next", true, "createdAt.asc", 25));

        var adminService =
                new com.surprising.gateway.provider.auth.service.AdminAuthService(
                        service.properties(), repository, service);
        var response =
                adminService.adminSessions(
                        "Bearer admin-token",
                        42L,
                        true,
                        new AuthPageQuery(
                                25,
                                new AdminCursorPage.Cursor(
                                        Instant.parse("2026-07-02T00:00:00Z"), 7L),
                                AuthPageQuery.Order.CREATED_ASC));

        assertThat(response.sessions()).containsExactly(session);
        assertThat(response.nextCursor()).isEqualTo("next");
        assertThat(response.hasMore()).isTrue();
        assertThat(response.sort()).isEqualTo("createdAt.asc");
        assertThat(response.limit()).isEqualTo(25);
        verify(repository)
                .sessionsPage(
                        42L,
                        true,
                        new AuthPageQuery(
                                25,
                                new AdminCursorPage.Cursor(
                                        Instant.parse("2026-07-02T00:00:00Z"), 7L),
                                AuthPageQuery.Order.CREATED_ASC));
    }

    @Test
    void adminUsersWithCursorReturnsRepositoryPage() {
        Instant now = Instant.parse("2026-07-02T00:00:00Z");
        when(jwtTokenService.verifySessionToken("admin-token"))
                .thenReturn(loggedIn(7L, "admin", List.of("ADMIN"), now.plusSeconds(60)));
        when(repository.user(7L)).thenReturn(Optional.of(admin(now)));
        AuthenticatedUser user =
                new AuthenticatedUser(42L, "user", null, "NORMAL", List.of("USER"), now);
        when(repository.usersPage(
                        new UserQueryFilter("user", null, "NORMAL"),
                        new AuthPageQuery(
                                50,
                                new AdminCursorPage.Cursor(
                                        Instant.parse("2026-07-02T00:00:00Z"), 7L),
                                AuthPageQuery.Order.CREATED_ASC)))
                .thenReturn(
                        new AdminCursorPage.CursorPage<>(
                                List.of(user), "next", true, "createdAt.asc", 50));

        var adminService =
                new com.surprising.gateway.provider.auth.service.AdminAuthService(
                        service.properties(), repository, service);
        var response =
                adminService.adminUsers(
                        "Bearer admin-token",
                        new UserQueryFilter("user", null, "NORMAL"),
                        new AuthPageQuery(
                                50,
                                new AdminCursorPage.Cursor(
                                        Instant.parse("2026-07-02T00:00:00Z"), 7L),
                                AuthPageQuery.Order.CREATED_ASC));

        assertThat(response.users()).containsExactly(user);
        assertThat(response.nextCursor()).isEqualTo("next");
        assertThat(response.hasMore()).isTrue();
        assertThat(response.sort()).isEqualTo("createdAt.asc");
        assertThat(response.limit()).isEqualTo(50);
        verify(repository)
                .usersPage(
                        new UserQueryFilter("user", null, "NORMAL"),
                        new AuthPageQuery(
                                50,
                                new AdminCursorPage.Cursor(now, 7L),
                                AuthPageQuery.Order.CREATED_ASC));
    }

    @Test
    void revokeUserSessionsRequiresTargetUserAndReturnsCount() {
        Instant now = Instant.parse("2026-07-02T00:00:00Z");
        when(jwtTokenService.verifySessionToken("admin-token"))
                .thenReturn(loggedIn(7L, "admin", List.of("ADMIN"), now.plusSeconds(60)));
        when(repository.user(7L)).thenReturn(Optional.of(admin(now)));
        when(repository.user(42L))
                .thenReturn(
                        Optional.of(
                                new AuthenticatedUser(
                                        42L, "user", null, "NORMAL", List.of("USER"), now)));
        when(repository.revokeUserSessions(eq(42L), any())).thenReturn(3);

        var adminService =
                new com.surprising.gateway.provider.auth.service.AdminAuthService(
                        service.properties(), repository, service);
        var response = adminService.revokeUserSessions("Bearer admin-token", 42L);

        assertThat(response.revoked()).isEqualTo(3);
        assertThat(response.revokedAt()).isNotNull();
        verify(repository).revokeUserSessions(eq(42L), any());
    }

    @Test
    void revokeSessionReturnsRevokedCount() {
        Instant now = Instant.parse("2026-07-02T00:00:00Z");
        when(jwtTokenService.verifySessionToken("admin-token"))
                .thenReturn(loggedIn(7L, "admin", List.of("ADMIN"), now.plusSeconds(60)));
        when(repository.user(7L)).thenReturn(Optional.of(admin(now)));
        when(repository.revokeSessionForAdmin(eq(88L), any())).thenReturn(1);

        var adminService =
                new com.surprising.gateway.provider.auth.service.AdminAuthService(
                        service.properties(), repository, service);
        var response = adminService.revokeSession("Bearer admin-token", 88L);

        assertThat(response.revoked()).isEqualTo(1);
        verify(repository).revokeSessionForAdmin(eq(88L), any());
    }

    @Test
    void revokeOtherSessionsKeepsTheCurrentSession() {
        Instant now = Instant.now();
        when(jwtTokenService.verifySessionToken("access-token"))
                .thenReturn(loggedIn(42L, "user", List.of("USER"), now.plusSeconds(60)));
        when(repository.revokeActiveForUserExcept(eq(42L), eq(42088L), any())).thenReturn(2);

        var response = service.revokeOtherSessions("Bearer access-token");

        assertThat(response.revoked()).isEqualTo(2);
        verify(repository).revokeActiveForUserExcept(eq(42L), eq(42088L), any());
    }

    @Test
    void requireAdminPermissionAllowsWildcardRolePermission() {
        fixture.state.putUser(
                com.surprising.gateway.provider.auth.state.AuthStateFixture.user(
                        7L, "NORMAL", List.of("ADMIN"), List.of("admin.gateway.*.write")));

        service.requireAdminPermission(7L, List.of("ADMIN"), "admin.gateway.account.write");
    }

    @Test
    void requireAdminPermissionRejectsMissingPermission() {
        fixture.state.putUser(
                com.surprising.gateway.provider.auth.state.AuthStateFixture.user(
                        7L, "NORMAL", List.of("ADMIN"), List.of("admin.users.read")));

        assertThatThrownBy(() ->
                        service.requireAdminPermission(7L, List.of("ADMIN"), "admin.users.write"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("admin permission required: admin.users.write");
    }

    @Test
    void superAdminBypassesPermissionLookup() {
        service.requireAdminPermission(7L, List.of("SUPER_ADMIN"), "admin.permissions.write");

        verifyNoInteractions(repository);
    }

    @Test
    void supportRoleCanAuthenticateAsAdminButNeedsSpecificPermission() {
        Instant now = Instant.parse("2026-07-02T00:00:00Z");
        when(jwtTokenService.verifySessionToken("support-token"))
                .thenReturn(loggedIn(9L, "support", List.of("SUPPORT"), now.plusSeconds(60)));
        fixture.state.putUser(
                com.surprising.gateway.provider.auth.state.AuthStateFixture.user(
                        9L, "NORMAL", List.of("SUPPORT"), List.of("admin.support.read")));

        JwtPrincipal principal =
                service.requireAdminPermission("Bearer support-token", "admin.support.read");

        assertThat(principal.roles()).containsExactly("SUPPORT");
        assertThatThrownBy(() ->
                        service.requireAdminPermission("Bearer support-token", "admin.users.write"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("admin permission required: admin.users.write");
    }

    @Test
    void loginReturnsChallengeWithoutIssuingTokens() {
        Instant now = Instant.now();
        when(repository.credentialByUsername("admin"))
                .thenReturn(
                        Optional.of(
                                new GatewayUserRepository.UserCredential(
                                        7L, "admin", null, "hash", "NORMAL", now)));
        when(passwordHasher.matches("password", "hash")).thenReturn(true);
        when(repository.user(7L)).thenReturn(Optional.of(admin(now)));
        var challenge =
                new LoginVerificationModels.ChallengeResponse(
                        true,
                        "challenge",
                        now.plusSeconds(300),
                        List.of(new LoginVerificationModels.Method("TOTP", null)),
                        false);
        when(loginVerification.begin(eq(7L), eq("hash"), any())).thenReturn(challenge);
        assertThat(
                        service.login(
                                new LoginRequest("admin", "password"),
                                new AuthClientMetadataBinding(
                                                new GatewayProperties(),
                                                org.mockito.Mockito.mock(
                                                        com.surprising.gateway.provider.service
                                                                .GatewayRequestLimits.class),
                                                org.mockito.Mockito.mock(
                                                        com.surprising.gateway.provider.support
                                                                .GatewayLimitRequestBinding.class))
                                        .bind(new MockHttpServletRequest())))
                .isSameAs(challenge);
        verifyNoInteractions(jwtTokenService);
        verify(repository, org.mockito.Mockito.never())
                .createSession(anyLong(), any(), any(), any(), any(), any());
    }

    @Test
    void loginDoesNotCheckMfaForNonAdminUsers() {
        Instant now = Instant.parse("2026-07-02T00:00:00Z");
        when(repository.credentialByUsername("user"))
                .thenReturn(
                        Optional.of(
                                new GatewayUserRepository.UserCredential(
                                        42L, "user", null, "hash", "NORMAL", now)));
        when(passwordHasher.matches("password", "hash")).thenReturn(true);
        when(repository.user(42L))
                .thenReturn(
                        Optional.of(
                                new AuthenticatedUser(
                                        42L, "user", null, "NORMAL", List.of("USER"), now)));
        when(jwtTokenService.createSessionToken(
                        eq(42L), eq("user"), eq(List.of("USER")), anyLong(), any()))
                .thenReturn("access");

        var response =
                (AuthResponse)
                        service.login(
                                new LoginRequest("user", "password"),
                                new AuthClientMetadataBinding(
                                                new GatewayProperties(),
                                                org.mockito.Mockito.mock(
                                                        com.surprising.gateway.provider.service
                                                                .GatewayRequestLimits.class),
                                                org.mockito.Mockito.mock(
                                                        com.surprising.gateway.provider.support
                                                                .GatewayLimitRequestBinding.class))
                                        .bind(new MockHttpServletRequest()));

        assertThat(response.accessToken()).isEqualTo("access");
        verifyNoInteractions(totpService);
    }

    @Test
    void logoutRevokesOnlyTheCurrentSession() {
        org.mockito.Mockito.doAnswer(
                        call -> {
                            fixture.state.endSessions(
                                    java.util.List.of(call.getArgument(0, Long.class)));
                            return null;
                        })
                .when(repository)
                .revokeSession(anyLong(), any());

        fixture.login(42L, 88L);
        service.logout(
                new JwtPrincipal(
                        42L,
                        "user",
                        "NORMAL",
                        List.of("USER"),
                        Instant.now().plusSeconds(60),
                        88L));
        verify(repository).revokeSession(eq(88L), any());
        assertThat(fixture.state.sessionExists(88L)).isFalse();
    }

    @Test
    void emailIsAcceptedAsLoginIdentifier() {
        Instant now = Instant.parse("2026-07-02T00:00:00Z");
        when(repository.credentialByEmail("user@example.com"))
                .thenReturn(
                        Optional.of(
                                new GatewayUserRepository.UserCredential(
                                        42L, null, "user@example.com", "hash", "NORMAL", now)));
        when(passwordHasher.matches("password", "hash")).thenReturn(true);
        when(repository.user(42L))
                .thenReturn(
                        Optional.of(
                                new AuthenticatedUser(
                                        42L,
                                        null,
                                        "user@example.com",
                                        "NORMAL",
                                        List.of("USER"),
                                        now)));
        when(jwtTokenService.createSessionToken(
                        eq(42L), eq(null), eq(List.of("USER")), anyLong(), any()))
                .thenReturn("access");

        var response =
                (AuthResponse)
                        service.login(
                                new LoginRequest("user@example.com", "password"),
                                new AuthClientMetadataBinding(
                                                new GatewayProperties(),
                                                org.mockito.Mockito.mock(
                                                        com.surprising.gateway.provider.service
                                                                .GatewayRequestLimits.class),
                                                org.mockito.Mockito.mock(
                                                        com.surprising.gateway.provider.support
                                                                .GatewayLimitRequestBinding.class))
                                        .bind(new MockHttpServletRequest()));

        assertThat(response.user().email()).isEqualTo("user@example.com");
        verify(repository).credentialByEmail("user@example.com");
    }

    @Test
    void registerAcceptsEmailAsPrimaryIdentityWithoutUsername() {
        Instant now = Instant.parse("2026-07-02T00:00:00Z");
        AuthenticatedUser user =
                new AuthenticatedUser(
                        42L, null, "user@example.com", "NORMAL", List.of("USER"), now);
        when(passwordHasher.hash("StrongPassword1!")).thenReturn("hash");
        when(repository.createUser(eq(null), eq("user@example.com"), eq("hash"), any()))
                .thenReturn(user);
        when(repository.user(42L)).thenReturn(Optional.of(user));
        when(jwtTokenService.createSessionToken(
                        eq(42L), eq(null), eq(List.of("USER")), anyLong(), any()))
                .thenReturn("access");

        var response =
                service.register(
                        new RegisterRequest(null, "StrongPassword1!", "user@example.com"),
                        new AuthClientMetadataBinding(
                                        new GatewayProperties(),
                                        org.mockito.Mockito.mock(
                                                com.surprising.gateway.provider.service
                                                        .GatewayRequestLimits.class),
                                        org.mockito.Mockito.mock(
                                                com.surprising.gateway.provider.support
                                                        .GatewayLimitRequestBinding.class))
                                .bind(new MockHttpServletRequest()));

        assertThat(response.user().email()).isEqualTo("user@example.com");
        assertThat(response.user().username()).isNull();
    }

    @Test
    void phoneRegistrationRemainsDisabledByDefault() {
        assertThatThrownBy(() ->
                        service.register(
                                new RegisterRequest(
                                        null, "StrongPassword1!", null, "+8613800138000"),
                                new AuthClientMetadataBinding(
                                                new GatewayProperties(),
                                                org.mockito.Mockito.mock(
                                                        com.surprising.gateway.provider.service
                                                                .GatewayRequestLimits.class),
                                                org.mockito.Mockito.mock(
                                                        com.surprising.gateway.provider.support
                                                                .GatewayLimitRequestBinding.class))
                                        .bind(new MockHttpServletRequest())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("phone registration is not enabled");
        verifyNoInteractions(passwordHasher, repository);
    }

    @Test
    void bearerStillChecksIpFromActualRequestContext() {
        Instant now = Instant.now();
        when(jwtTokenService.verifySessionToken("token"))
                .thenReturn(loggedIn(42L, "user", List.of("USER"), now.plusSeconds(60)));
        fixture.state.putUser(
                com.surprising.gateway.provider.auth.state.AuthStateFixture.userWithBlockedIps(
                        42L, java.util.Set.of("203.0.113.7")));
        var http = new MockHttpServletRequest();
        http.setRemoteAddr("203.0.113.7");
        http.addHeader("X-Device-Id", "malformed-device-is-irrelevant-to-bearer");
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(http));
        try {
            assertThatThrownBy(() -> service.authenticateBearer("Bearer token"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("blocked");
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }
    }

    @Test
    void verifyingABearerNeverTouchesTheDatabase() {
        when(jwtTokenService.verifySessionToken("token"))
                .thenReturn(loggedIn(42L, "user", List.of("USER"), Instant.now().plusSeconds(60)));
        for (int i = 0; i < 3; i++)
            assertThat(service.authenticateBearer("Bearer token").userId()).isEqualTo(42L);
        verifyNoInteractions(repository, accessBlocks, legal);
    }

    @Test
    void bearerWithoutAValkeySessionIsRejectedWithoutFallingBackToTheDatabase() {
        when(jwtTokenService.verifySessionToken("token"))
                .thenReturn(
                        new JwtPrincipal(
                                42L,
                                "user",
                                "UNKNOWN",
                                List.of("USER"),
                                Instant.now().plusSeconds(60),
                                99L));
        assertThatThrownBy(() -> service.authenticateBearer("Bearer token"))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(repository);
    }

    @Test
    void bearerIsRejectedAsInvalidWhenValkeyIsDownAndNothingIsCachedLocally() {
        when(jwtTokenService.verifySessionToken("token"))
                .thenReturn(
                        new JwtPrincipal(
                                42L,
                                "user",
                                "UNKNOWN",
                                List.of("USER"),
                                Instant.now().plusSeconds(60),
                                42088L));
        fixture.backend.down = true;
        assertThatThrownBy(() -> service.authenticateBearer("Bearer token"))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(repository);
    }

    @Test
    void bearerKeepsWorkingFromTheLocalCacheWhileValkeyIsDown() {
        when(jwtTokenService.verifySessionToken("token"))
                .thenReturn(loggedIn(42L, "user", List.of("USER"), Instant.now().plusSeconds(60)));
        service.authenticateBearer("Bearer token");
        fixture.backend.down = true;
        fixture.backend.clock.addAndGet(30_000);
        assertThat(service.authenticateBearer("Bearer token").userId()).isEqualTo(42L);
        fixture.backend.clock.addAndGet(31_000);
        assertThatThrownBy(() -> service.authenticateBearer("Bearer token"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void logoutKickPasswordChangeBanAndTokenForgeryInvalidateTheNextRequest() {
        when(jwtTokenService.verifySessionToken("token"))
                .thenReturn(loggedIn(42L, "user", List.of("USER"), Instant.now().plusSeconds(60)));
        service.authenticateBearer("Bearer token");
        // 封禁：用户状态改为 FROZEN
        fixture.state.putUser(
                com.surprising.gateway.provider.auth.state.AuthStateFixture.user(
                        42L, "FROZEN", List.of("USER"), List.of()));
        assertThatThrownBy(() -> service.authenticateBearer("Bearer token"))
                .isInstanceOf(IllegalStateException.class);
        // 解封后恢复
        fixture.state.putUser(
                com.surprising.gateway.provider.auth.state.AuthStateFixture.user(
                        42L, "NORMAL", List.of("USER"), List.of()));
        assertThat(service.authenticateBearer("Bearer token").userId()).isEqualTo(42L);
        // 踢下线/改密码/退出：会话被删除
        fixture.state.endSessions(List.of(42088L));
        assertThatThrownBy(() -> service.authenticateBearer("Bearer token"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sessionTokenForAnotherUsersSessionIsRejected() {
        loggedIn(43L, "other", List.of("USER"), Instant.now().plusSeconds(60));
        when(jwtTokenService.verifySessionToken("token"))
                .thenReturn(
                        new JwtPrincipal(
                                42L,
                                "user",
                                "UNKNOWN",
                                List.of("USER"),
                                Instant.now().plusSeconds(60),
                                43088L));
        assertThatThrownBy(() -> service.authenticateBearer("Bearer token"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** 造出已登录状态：Valkey 里有用户和会话，返回令牌验签后的主体（会话ID = 用户ID*1000+88）。 */
    private JwtPrincipal loggedIn(
            long userId, String username, List<String> roles, Instant expiresAt) {
        long sessionId = userId * 1000 + 88;
        fixture.state.putUser(
                new com.surprising.gateway.provider.auth.state.UserState(
                        userId,
                        username,
                        null,
                        null,
                        Instant.EPOCH,
                        "NORMAL",
                        roles,
                        List.of(),
                        new java.util.LinkedHashSet<>(),
                        new java.util.LinkedHashSet<>(),
                        false));
        fixture.startSession(userId, sessionId);
        return new JwtPrincipal(userId, username, "UNKNOWN", roles, expiresAt, sessionId);
    }

    private AuthenticatedUser admin(Instant now) {
        return new AuthenticatedUser(7L, "admin", null, "NORMAL", List.of("ADMIN"), now);
    }
}
