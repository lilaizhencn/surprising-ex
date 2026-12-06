package com.surprising.gateway.provider.auth.controller;

import static com.surprising.gateway.provider.controller.GatewayControllerSupport.run;

import com.surprising.gateway.provider.auth.model.*;
import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.service.*;
import com.surprising.gateway.provider.auth.utils.ClientIpResolver;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.gateway.provider.exception.GatewayExceptions.SecurityVerificationRequiredException;
import com.surprising.gateway.provider.interceptor.GatewayAccessSupport;
import com.surprising.gateway.provider.model.GatewayModels.*;
import com.surprising.gateway.provider.service.UserAccessService;
import com.surprising.gateway.provider.telegram.bot.model.*;
import com.surprising.gateway.provider.telegram.bot.model.TelegramBotModels.*;
import com.surprising.gateway.provider.telegram.bot.service.TelegramBotSecurityService;
import com.surprising.trading.api.utils.Guards;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/security")
public class UserSecurityController {
    private final AuthService authService;
    private final UserSecurityService securityService;
    private final LoginVerificationService loginVerification;
    private final SensitiveActionVerificationService verificationService;
    private final AuthPersistenceService persistence;
    private final UserAccessService access;
    private final ClientIpResolver clientIpResolver;
    private final TelegramBotSecurityService telegramSecurity;

    public UserSecurityController(
            AuthService authService,
            UserSecurityService securityService,
            LoginVerificationService loginVerification,
            SensitiveActionVerificationService verificationService,
            AuthPersistenceService persistence,
            UserAccessService access,
            GatewayProperties properties) {
        this(
                authService,
                securityService,
                loginVerification,
                verificationService,
                persistence,
                access,
                properties,
                null);
    }

    @Autowired
    public UserSecurityController(
            AuthService authService,
            UserSecurityService securityService,
            LoginVerificationService loginVerification,
            SensitiveActionVerificationService verificationService,
            AuthPersistenceService persistence,
            UserAccessService access,
            GatewayProperties properties,
            @Autowired(required = false) TelegramBotSecurityService telegramSecurity) {
        this.authService = authService;
        this.securityService = securityService;
        this.loginVerification = loginVerification;
        this.verificationService = verificationService;
        this.persistence = persistence;
        this.access = access;
        this.clientIpResolver = new ClientIpResolver(properties);
        this.telegramSecurity = telegramSecurity;
    }

    @GetMapping("/mfa")
    public UserSecurityService.UserMfaStatus mfaStatus(
            @RequestHeader("Authorization") String authorization) {
        return securityService.status(principal(authorization).userId());
    }

    @PostMapping("/mfa/enroll")
    public LoginVerificationModels.BindingResponse beginMfaEnrollment(
            @RequestHeader("Authorization") String auth,
            @Valid @RequestBody MfaChangeStartRequest req) {
        return beginMfaChange(auth, req, true);
    }

    @PostMapping("/mfa/confirm")
    public UserSecurityService.UserMfaStatus confirmMfaEnrollment(
            @RequestHeader("Authorization") String auth,
            @Valid @RequestBody MfaChangeConfirmation req) {
        return confirmMfaChange(auth, req);
    }

    @PostMapping("/mfa/disable")
    public LoginVerificationModels.BindingResponse beginMfaDisable(
            @RequestHeader("Authorization") String auth,
            @Valid @RequestBody MfaChangeStartRequest req) {
        return beginMfaChange(auth, req, false);
    }

    @PostMapping("/mfa/disable/confirm")
    public UserSecurityService.UserMfaStatus confirmMfaDisable(
            @RequestHeader("Authorization") String auth,
            @Valid @RequestBody MfaChangeConfirmation req) {
        return confirmMfaChange(auth, req);
    }

    private LoginVerificationModels.BindingResponse beginMfaChange(
            String auth, MfaChangeStartRequest req, boolean enabled) {
        var p = principal(auth);
        return loginVerification.beginBinding(
                p.userId(),
                "TOTP",
                new LoginVerificationModels.SettingRequest(req.currentPassword(), null, enabled),
                Instant.now(),
                authService.primaryAuthenticatedAt(p));
    }

    private UserSecurityService.UserMfaStatus confirmMfaChange(
            String auth, MfaChangeConfirmation req) {
        var p = principal(auth);
        loginVerification.confirmBinding(
                p.userId(),
                "TOTP",
                new LoginVerificationModels.SettingConfirmation(req.currentPassword(), req.codes()),
                Instant.now(),
                authService.primaryAuthenticatedAt(p));
        return securityService.status(p.userId());
    }

    @PostMapping("/password")
    public void changePassword(
            @RequestHeader("Authorization") String auth,
            @Valid @RequestBody ChangePasswordRequest req) {
        long uid = principal(auth).userId();
        mapAccessFailure(() -> {
            access.changePassword(
                    uid, req.currentPassword(), req.newPassword(), req.emailCode(), req.totpCode());
            return null;
        });
    }

    @GetMapping("/scenes")
    public List<UserSecurityService.Scene> scenes(@RequestHeader("Authorization") String auth) {
        return securityService.scenes(principal(auth).userId());
    }

    @PutMapping("/scenes/{sceneCode}")
    public UserSecurityService.Scene updateScene(
            @RequestHeader("Authorization") String auth,
            @PathVariable String sceneCode,
            @Valid @RequestBody UserSecuritySceneUpdateRequest req) {
        long uid = principal(auth).userId();
        return mapAccessFailure(() ->
                access.updateScene(uid, sceneCode, req.enabled(), req.emailCode(), req.totpCode()));
    }

    @GetMapping("/sessions")
    public AdminSessionQueryResponse sessions(
            @RequestHeader("Authorization") String auth,
            @RequestParam(value = "active", defaultValue = "true") Boolean active,
            @RequestParam(value = "limit", defaultValue = "100") int limit,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "sort", required = false) String sort) {
        return run(
                HttpStatus.BAD_REQUEST,
                null,
                () -> {
                    long uid = principal(auth).userId();
                    AuthPageRequestBinding.sessionUser(uid);
                    var page =
                            persistence.sessionsPage(
                                    uid,
                                    active,
                                    AuthPageRequestBinding.created(limit, cursor, sort));
                    return new AdminSessionQueryResponse(
                            page.items().size(),
                            page.items(),
                            page.nextCursor(),
                            page.hasMore(),
                            page.sort(),
                            page.limit());
                });
    }

    @GetMapping("/devices")
    public List<UserDeviceStatus> devices(
            @RequestHeader("Authorization") String auth,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        requireAccessPage(limit, offset);
        return access.devices(principal(auth), limit, offset);
    }

    @PostMapping("/devices/{deviceId}/revoke")
    public AdminSessionRevokeResponse revokeDevice(
            @RequestHeader("Authorization") String auth, @PathVariable String deviceId) {
        return access.revokeDevice(principal(auth).userId(), normalizedDeviceId(deviceId));
    }

    @PostMapping("/devices/{deviceId}/block")
    public void blockDevice(
            @RequestHeader("Authorization") String auth,
            @PathVariable String deviceId,
            @RequestBody AccessChangeRequest req) {
        var p = principal(auth);
        String dev = normalizedDeviceId(deviceId);
        mapAccessFailure(() -> {
            access.blockDevice(p, dev, req.emailCode(), req.totpCode());
            return null;
        });
    }

    @PostMapping("/devices/{deviceId}/unblock")
    public void unblockDevice(
            @RequestHeader("Authorization") String auth,
            @PathVariable String deviceId,
            @RequestBody AccessChangeRequest req) {
        long uid = principal(auth).userId();
        String dev = normalizedDeviceId(deviceId);
        mapAccessFailure(() -> {
            access.unblockDevice(uid, dev, req.emailCode(), req.totpCode());
            return null;
        });
    }

    @GetMapping("/ips")
    public List<UserIpStatus> ips(
            @RequestHeader("Authorization") String auth,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        requireAccessPage(limit, offset);
        return access.ips(principal(auth).userId(), limit, offset);
    }

    @PostMapping("/ips/block")
    public void blockIp(
            @RequestHeader("Authorization") String auth,
            @RequestBody IpAccessChangeRequest req,
            HttpServletRequest httpReq) {
        long uid = principal(auth).userId();
        String ip = normalizedIp(req.ipAddress()), currentIp = clientIpResolver.resolve(httpReq);
        mapAccessFailure(() -> {
            access.blockIp(uid, ip, currentIp, req.emailCode(), req.totpCode());
            return null;
        });
    }

    @PostMapping("/ips/unblock")
    public void unblockIp(
            @RequestHeader("Authorization") String auth, @RequestBody IpAccessChangeRequest req) {
        long uid = principal(auth).userId();
        String ip = normalizedIp(req.ipAddress());
        mapAccessFailure(() -> {
            access.unblockIp(uid, ip, req.emailCode(), req.totpCode());
            return null;
        });
    }

    @PostMapping("/sessions/{sessionId}/revoke")
    public AdminSessionRevokeResponse revokeSession(
            @RequestHeader("Authorization") String auth, @PathVariable long sessionId) {
        return run(
                HttpStatus.BAD_REQUEST,
                null,
                () -> {
                    Instant now = Instant.now();
                    int revoked =
                            persistence.revokeSessionForUser(
                                    principal(auth).userId(), sessionId, now);
                    if (revoked == 0)
                        throw new ResponseStatusException(
                                HttpStatus.NOT_FOUND, "session not found");
                    return new AdminSessionRevokeResponse(revoked, now);
                });
    }

    @PostMapping("/sessions/revoke-all")
    public AdminSessionRevokeResponse revokeAllSessions(
            @RequestHeader("Authorization") String auth) {
        return run(HttpStatus.BAD_REQUEST, null, () -> authService.revokeOtherSessions(auth));
    }

    @GetMapping("/login-history")
    public LoginLogQueryResponse loginHistory(
            @RequestHeader("Authorization") String auth,
            @RequestParam(value = "result", required = false) String result,
            @RequestParam(value = "limit", defaultValue = "100") int limit,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "sort", required = false) String sort) {
        return run(
                HttpStatus.BAD_REQUEST,
                null,
                () -> {
                    var page =
                            persistence.loginLogPage(
                                    principal(auth).userId(),
                                    AuditLogRequestBinding.result(result),
                                    AuditLogRequestBinding.page(limit, cursor, sort));
                    return new LoginLogQueryResponse(
                            page.items().size(),
                            page.items(),
                            page.nextCursor(),
                            page.hasMore(),
                            page.sort(),
                            page.limit());
                });
    }

    @PostMapping("/verification/challenge")
    public SensitiveActionVerificationService.IssuedChallenge issueChallenge(
            @RequestHeader("Authorization") String auth,
            @Valid @RequestBody SensitiveChallengeRequest req,
            HttpServletRequest httpReq) {
        return run(
                HttpStatus.BAD_REQUEST,
                HttpStatus.SERVICE_UNAVAILABLE,
                () ->
                        verificationService.issue(
                                principal(auth).userId(),
                                req.sceneCode(),
                                httpReq.getRemoteAddr(),
                                Instant.now()));
    }

    @PostMapping("/verification/verify")
    public boolean verifyChallenge(
            @RequestHeader("Authorization") String auth,
            @Valid @RequestBody SensitiveChallengeVerificationRequest req) {
        return run(
                HttpStatus.BAD_REQUEST,
                null,
                () ->
                        verificationService.verify(
                                principal(auth).userId(),
                                req.sceneCode(),
                                req.emailCode(),
                                req.totpCode(),
                                Instant.now()));
    }

    @GetMapping("/telegram-bot")
    public TelegramSecuritySettings telegramSecuritySettings(
            @RequestHeader("Authorization") String auth) {
        return requireTelegramSecurity().getSettings(principal(auth).userId());
    }

    @PostMapping("/telegram-bot")
    public TelegramSecuritySettings updateTelegramSecuritySettings(
            @RequestHeader("Authorization") String auth,
            @RequestBody TelegramSecurityUpdateRequest req) {
        var svc = requireTelegramSecurity();
        long uid = principal(auth).userId();
        if (req != null && Guards.hasText(req.pin())) svc.setTradePin(uid, req.pin());
        if (req != null && Guards.hasText(req.mode()))
            svc.updateSecurityMode(uid, TelegramSecurityMode.fromString(req.mode()));
        return svc.getSettings(uid);
    }

    @ExceptionHandler(LoginVerificationService.VerificationFailure.class)
    public ResponseEntity<Map<String, String>> mfaFailure(
            LoginVerificationService.VerificationFailure ex) {
        return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
    }

    private TelegramBotSecurityService requireTelegramSecurity() {
        if (telegramSecurity == null)
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "Telegram bot security not configured");
        return telegramSecurity;
    }

    private JwtPrincipal principal(String authorization) {
        return GatewayAccessSupport.authenticateBearerPrincipal(authService, authorization);
    }

    private <T> T mapAccessFailure(Supplier<T> action) {
        try {
            return action.get();
        } catch (SecurityVerificationRequiredException ex) {
            throw new ResponseStatusException(
                    HttpStatus.PRECONDITION_REQUIRED, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    private void requireAccessPage(int limit, int offset) {
        if (limit < 1 || limit > 500 || offset < 0 || offset > 10000)
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "limit must be 1-500 and offset 0-10000");
    }

    private String normalizedDeviceId(String deviceId) {
        try {
            String canonical = UUID.fromString(deviceId).toString();
            if (!canonical.equalsIgnoreCase(deviceId)) throw new IllegalArgumentException();
            return canonical;
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid device ID", ex);
        }
    }

    private String normalizedIp(String ipAddress) {
        String value = ipAddress == null ? "" : ipAddress.trim();
        if (value.contains("/") || !clientIpResolver.isValidRule(value))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid IP address");
        return value;
    }

    public record AccessChangeRequest(String emailCode, String totpCode) {}

    public record IpAccessChangeRequest(String ipAddress, String emailCode, String totpCode) {}

    public record MfaChangeStartRequest(@Size(max = 128) String currentPassword) {}

    public record MfaChangeConfirmation(
            @Size(max = 128) String currentPassword,
            @Valid @NotNull LoginVerificationModels.VerifyRequest codes) {}

    public record TelegramSecurityUpdateRequest(String mode, String pin) {}
}
