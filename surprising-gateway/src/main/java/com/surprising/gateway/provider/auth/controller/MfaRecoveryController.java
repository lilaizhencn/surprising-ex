package com.surprising.gateway.provider.auth.controller;

import static com.surprising.gateway.provider.controller.GatewayControllerSupport.run;

import com.surprising.gateway.provider.auth.model.AuthModels.JwtPrincipal;
import com.surprising.gateway.provider.auth.model.CurrentUser;
import com.surprising.gateway.provider.auth.repository.MfaRecoveryRepository;
import com.surprising.gateway.provider.auth.service.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
public class MfaRecoveryController {
    private final AuthService auth;
    private final MfaRecoveryService recovery;

    public MfaRecoveryController(AuthService auth, MfaRecoveryService recovery) {
        this.auth = auth;
        this.recovery = recovery;
    }

    @PostMapping("/api/v1/security/mfa/recovery/challenge")
    public MfaRecoveryService.RecoveryChallenge issue(
            @CurrentUser long userId,
            @Valid @RequestBody RecoveryChallengeRequest req,
            HttpServletRequest httpReq) {
        return run(
                HttpStatus.BAD_REQUEST,
                HttpStatus.PRECONDITION_REQUIRED,
                () ->
                        recovery.issue(
                                userId,
                                req.currentPassword(),
                                httpReq.getRemoteAddr(),
                                Instant.now()));
    }

    @PostMapping("/api/v1/security/mfa/recovery")
    public MfaRecoveryRepository.RecoveryRequest submit(
            @CurrentUser long userId, @Valid @RequestBody RecoverySubmitRequest req) {
        return run(
                HttpStatus.BAD_REQUEST,
                HttpStatus.PRECONDITION_REQUIRED,
                () ->
                        recovery.submit(
                                userId,
                                new MfaRecoveryService.RecoverySubmission(
                                        req.challengeId(),
                                        req.currentPassword(),
                                        req.code(),
                                        req.reason()),
                                Instant.now()));
    }

    @GetMapping("/api/v1/security/mfa/recovery")
    public MfaRecoveryRepository.RecoveryRequest status(@CurrentUser long userId) {
        return recovery.status(userId);
    }

    @GetMapping("/api/v1/admin/compliance/mfa-recovery")
    public List<MfaRecoveryRepository.RecoveryRequest> pending(
            @RequestHeader("Authorization") String bearer) {
        auth.requireAdminPermission(bearer, "admin.compliance.read");
        return recovery.pending();
    }

    @PostMapping("/api/v1/admin/compliance/mfa-recovery/{requestId}/decision")
    public MfaRecoveryRepository.RecoveryRequest decide(
            @RequestHeader("Authorization") String bearer,
            @PathVariable long requestId,
            @Valid @RequestBody RecoveryDecisionRequest req,
            HttpServletRequest httpReq) {
        return run(
                HttpStatus.BAD_REQUEST,
                HttpStatus.FORBIDDEN,
                () -> {
                    JwtPrincipal admin =
                            auth.requireAdminPermission(bearer, "admin.compliance.write");
                    return recovery.decide(
                            requestId,
                            admin,
                            req.approved(),
                            req.reason(),
                            httpReq.getHeader("User-Agent"),
                            httpReq.getRemoteAddr(),
                            Instant.now());
                });
    }

    public record RecoveryChallengeRequest(@NotBlank @Size(max = 128) String currentPassword) {}

    public record RecoverySubmitRequest(
            long challengeId,
            @NotBlank @Size(max = 128) String currentPassword,
            @NotBlank @Size(min = 6, max = 6) String code,
            @NotBlank @Size(min = 8, max = 500) String reason) {}

    public record RecoveryDecisionRequest(
            boolean approved, @NotBlank @Size(min = 8, max = 500) String reason) {}
}
