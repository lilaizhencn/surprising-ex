package com.surprising.gateway.provider.auth.controller;

import static com.surprising.gateway.provider.controller.GatewayControllerSupport.run;

import com.surprising.gateway.provider.auth.exception.AccountFrozenException;
import com.surprising.gateway.provider.auth.model.*;
import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.service.*;
import com.surprising.gateway.provider.auth.support.AuthClientMetadataBinding;
import com.surprising.gateway.provider.interceptor.GatewayAccessSupport;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.Map;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {
    private final AuthClientMetadataBinding clients;
    private final AuthService authService;
    private final PasswordResetService passwordResetService;

    public AuthController(
            AuthService authService,
            PasswordResetService passwordResetService,
            AuthClientMetadataBinding clients) {
        this.clients = clients;
        this.authService = authService;
        this.passwordResetService = passwordResetService;
    }

    @PostMapping("/register")
    public AuthResponse register(
            @Valid @RequestBody RegisterRequest req, HttpServletRequest httpReq) {
        return run(
                HttpStatus.BAD_REQUEST,
                HttpStatus.SERVICE_UNAVAILABLE,
                () ->
                        authService.register(
                                AuthRequestBinding.register(req), clients.bind(httpReq)));
    }

    @PostMapping("/verify-email")
    public boolean verifyEmail(
            @RequestHeader("Authorization") String auth,
            @Valid @RequestBody EmailVerificationRequest req) {
        return run(
                HttpStatus.BAD_REQUEST,
                HttpStatus.UNAUTHORIZED,
                () -> authService.verifyEmail(auth, req));
    }

    @PostMapping("/resend-email-verification")
    public EmailVerificationService.IssuedChallenge resendEmailVerification(
            @RequestHeader("Authorization") String auth) {
        return run(
                HttpStatus.BAD_REQUEST,
                HttpStatus.UNAUTHORIZED,
                () -> authService.resendEmailVerification(auth));
    }

    @PostMapping("/forgot-password")
    public PasswordResetResponse forgotPassword(
            @Valid @RequestBody PasswordResetStartRequest req, HttpServletRequest httpReq) {
        return run(
                HttpStatus.BAD_REQUEST,
                HttpStatus.SERVICE_UNAVAILABLE,
                () ->
                        new PasswordResetResponse(
                                passwordResetService
                                        .requestPasswordReset(
                                                req.identifier(),
                                                httpReq.getRemoteAddr(),
                                                Instant.now())
                                        .accepted()));
    }

    @PostMapping("/reset-password")
    public PasswordResetResponse resetPassword(@Valid @RequestBody PasswordResetRequest req) {
        return run(
                HttpStatus.BAD_REQUEST,
                null,
                () -> {
                    if (!passwordResetService
                            .resetPassword(
                                    req.identifier(), req.code(), req.newPassword(), Instant.now())
                            .accepted())
                        throw new ResponseStatusException(
                                HttpStatus.BAD_REQUEST, "invalid or expired reset code");
                    return new PasswordResetResponse(true);
                });
    }

    @PostMapping("/login")
    public LoginResult login(@Valid @RequestBody LoginRequest req, HttpServletRequest httpReq) {
        try {
            return authService.login(AuthRequestBinding.login(req), clients.bind(httpReq));
        } catch (AccountFrozenException ex) {
            throw ex;
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, ex.getMessage(), ex);
        } catch (IllegalStateException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        }
    }

    @PostMapping("/login/verify")
    public AuthResponse verifyLogin(
            @Valid @RequestBody LoginVerificationModels.VerifyRequest req,
            HttpServletRequest httpReq) {
        return authService.verifyLogin(req, clients.bind(httpReq));
    }

    @ExceptionHandler(LoginVerificationService.VerificationFailure.class)
    public ResponseEntity<Map<String, String>> verificationFailure(
            LoginVerificationService.VerificationFailure ex) {
        int status =
                ex.getMessage().contains("RATE_LIMITED")
                        ? 429
                        : ex.getMessage().contains("UNAVAILABLE")
                                        || ex.getMessage().contains("DELIVERY_FAILED")
                                ? 503
                                : 400;
        return ResponseEntity.status(status).body(Map.of("message", ex.getMessage()));
    }

    @GetMapping("/session")
    public ResponseEntity<AuthResponse> session(@RequestHeader("Authorization") String auth) {
        var principal = GatewayAccessSupport.authenticateBearerPrincipal(authService, auth);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(authService.currentSession(principal));
    }

    @GetMapping("/me")
    public JwtPrincipal me(@RequestHeader("Authorization") String auth) {
        return GatewayAccessSupport.authenticateBearerPrincipal(authService, auth);
    }
}
