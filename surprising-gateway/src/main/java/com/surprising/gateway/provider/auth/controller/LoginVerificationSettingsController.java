package com.surprising.gateway.provider.auth.controller;

import com.surprising.gateway.provider.auth.model.AuthModels.JwtPrincipal;
import com.surprising.gateway.provider.auth.model.CurrentUser;
import com.surprising.gateway.provider.auth.model.LoginVerificationModels.*;
import com.surprising.gateway.provider.auth.service.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

/** 登录因素的绑定入口；必须验证已有全部因素及新联系方式，成功后才启用。 */
@RestController
@RequestMapping("/api/v1/security/login-verification")
public class LoginVerificationSettingsController {
    private final AuthService auth;
    private final LoginVerificationService verification;

    public LoginVerificationSettingsController(
            AuthService auth, LoginVerificationService verification) {
        this.auth = auth;
        this.verification = verification;
    }

    @GetMapping
    public List<Setting> methods(@CurrentUser long userId) {
        return verification.settings(userId);
    }

    @GetMapping("/authentication")
    public ResponseEntity<PrimaryAuthentication> authentication(@CurrentUser JwtPrincipal p) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(
                        verification.primaryAuthentication(
                                p.userId(), Instant.now(), auth.primaryAuthenticatedAt(p)));
    }

    @PostMapping("/{method}/verify-password")
    public void verifyPassword(
            @CurrentUser JwtPrincipal p,
            @PathVariable String method,
            @Valid @RequestBody PasswordVerificationRequest req) {
        verification.verifySettingPassword(
                p.userId(),
                method,
                req.currentPassword(),
                Instant.now(),
                auth.primaryAuthenticatedAt(p));
    }

    public record PasswordVerificationRequest(@Size(max = 128) String currentPassword) {}

    @PostMapping("/{method}/bind")
    public BindingResponse begin(
            @CurrentUser JwtPrincipal p,
            @PathVariable String method,
            @Valid @RequestBody SettingRequest req) {
        return verification.beginBinding(
                p.userId(), method, req, Instant.now(), auth.primaryAuthenticatedAt(p));
    }

    @PostMapping("/{method}/resend")
    public ChallengeResponse resend(
            @CurrentUser long userId,
            @PathVariable String method,
            @Valid @RequestBody ResendRequest req) {
        return verification.resendBindingCode(userId, method, req, Instant.now());
    }

    @PostMapping("/{method}/confirm")
    public void confirm(
            @CurrentUser JwtPrincipal p,
            @PathVariable String method,
            @Valid @RequestBody SettingConfirmation req) {
        verification.confirmBinding(
                p.userId(), method, req, Instant.now(), auth.primaryAuthenticatedAt(p));
    }
}
