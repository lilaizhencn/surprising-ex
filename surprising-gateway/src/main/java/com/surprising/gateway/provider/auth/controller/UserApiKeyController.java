package com.surprising.gateway.provider.auth.controller;

import static com.surprising.gateway.provider.controller.GatewayControllerSupport.run;
import static com.surprising.gateway.provider.controller.GatewayControllerSupport.runVoid;

import com.surprising.gateway.provider.auth.model.ApiKeyModels.*;
import com.surprising.gateway.provider.auth.service.GatewayApiKeyService;
import com.surprising.gateway.provider.auth.support.ApiKeyRequestBinding;
import com.surprising.gateway.provider.config.GatewayProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/security/api-keys")
public class UserApiKeyController {
    private final GatewayApiKeyService service;
    private final ApiKeyRequestBinding binding;

    public UserApiKeyController(GatewayApiKeyService service, GatewayProperties properties) {
        this.service = service;
        this.binding = new ApiKeyRequestBinding(properties);
    }

    @GetMapping
    public List<ApiKeyView> list(@RequestHeader("Authorization") String auth) {
        return service.list(auth);
    }

    @PostMapping
    public CreatedApiKey create(
            @RequestHeader("Authorization") String auth,
            @RequestHeader(value = "X-Security-Email-Code", required = false) String emailCode,
            @RequestHeader(value = "X-Security-TOTP-Code", required = false) String totpCode,
            @Valid @RequestBody CreateApiKeyRequest req,
            HttpServletRequest httpReq) {
        return run(
                HttpStatus.BAD_REQUEST,
                null,
                () ->
                        service.create(
                                auth,
                                binding.label(req.label()),
                                binding.normalizePermissions(req.permissions()),
                                binding.normalizeIpAllowlist(req.ipAllowlist()),
                                req.subUserId(),
                                emailCode,
                                totpCode,
                                httpReq.getRemoteAddr()));
    }

    @DeleteMapping
    public void revoke(
            @RequestHeader("Authorization") String auth,
            @RequestHeader(value = "X-Security-Email-Code", required = false) String emailCode,
            @RequestHeader(value = "X-Security-TOTP-Code", required = false) String totpCode,
            @RequestBody RevokeApiKeyRequest req,
            HttpServletRequest httpReq) {
        runVoid(
                HttpStatus.BAD_REQUEST,
                null,
                () ->
                        service.revoke(
                                auth,
                                binding.requireApiKey(req.apiKey()),
                                emailCode,
                                totpCode,
                                httpReq.getRemoteAddr()));
    }

    @PatchMapping
    public void update(
            @RequestHeader("Authorization") String auth,
            @RequestHeader(value = "X-Security-Email-Code", required = false) String emailCode,
            @RequestHeader(value = "X-Security-TOTP-Code", required = false) String totpCode,
            @Valid @RequestBody UpdateApiKeyRequest req,
            HttpServletRequest httpReq) {
        runVoid(
                HttpStatus.BAD_REQUEST,
                null,
                () ->
                        service.update(
                                auth,
                                binding.requireApiKey(req.apiKey()),
                                binding.label(req.label()),
                                binding.normalizePermissions(req.permissions()),
                                binding.normalizeIpAllowlist(req.ipAllowlist()),
                                emailCode,
                                totpCode,
                                httpReq.getRemoteAddr()));
    }
}
