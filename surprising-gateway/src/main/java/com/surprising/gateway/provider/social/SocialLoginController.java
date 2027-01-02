package com.surprising.gateway.provider.social;

import com.surprising.gateway.provider.auth.support.AuthClientMetadataBinding;
import com.surprising.gateway.provider.controller.advice.GlobalGatewayExceptionHandler;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 统一第三方 OAuth 登录端点（X / Instagram）。 */
@RestController
@RequestMapping("/api/v1/auth/social")
@RequiredArgsConstructor
public class SocialLoginController {
    private final SocialLoginService login;
    private final AuthClientMetadataBinding clients;

    @GetMapping("/providers")
    public ResponseEntity<Map<String, SocialLoginService.ProviderStatus>> providers() {
        return noStore().body(login.providers());
    }

    @PostMapping("/{provider}/start")
    public ResponseEntity<SocialLoginService.Started> start(
            @PathVariable String provider,
            @RequestHeader("X-Device-Id") String deviceId,
            @RequestBody(required = false) StartRequest request,
            HttpServletRequest http) {
        try {
            SocialProvider p = SocialLoginService.parseLoginProvider(provider);
            String callbackUrl = buildCallbackUrl(http, p);
            return noStore()
                    .body(
                            login.start(
                                    p,
                                    deviceId,
                                    request == null ? null : request.inviteCode(),
                                    callbackUrl));
        } catch (IllegalStateException ex) {
            throw new GlobalGatewayExceptionHandler.StatusException(
                    HttpStatus.SERVICE_UNAVAILABLE.value(), ex.getMessage());
        }
    }

    @GetMapping(value = "/{provider}/callback", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> callback(
            @PathVariable String provider,
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String code,
            @RequestParam(required = false) String error,
            HttpServletRequest http) {
        boolean success = false;
        int status = 200;
        try {
            SocialProvider p = SocialLoginService.parseLoginProvider(provider);
            success = login.handleCallback(p, state, code, error, buildCallbackUrl(http, p));
        } catch (IllegalArgumentException invalid) {
            status = 400;
        } catch (RuntimeException unavailable) {
            status = 503;
        }
        String title = success ? "授权完成" : "授权未完成";
        String message = success ? "请返回 AETERN 继续登录。" : "请返回 AETERN 重新发起登录。";
        String nonce = UUID.randomUUID().toString();
        String closeScript =
                success
                        ? "<script nonce=\""
                                + nonce
                                + "\">setTimeout(function(){window.close();},400);</script>"
                        : "";
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .header(
                        "Content-Security-Policy",
                        "default-src 'none'; base-uri 'none'; frame-ancestors 'none'; "
                                + "script-src 'nonce-"
                                + nonce
                                + "'; style-src 'nonce-"
                                + nonce
                                + "'")
                .header("Referrer-Policy", "no-referrer")
                .contentType(new MediaType("text", "html", StandardCharsets.UTF_8))
                .body(
                        "<!doctype html><html lang=\"zh-CN\"><meta charset=\"utf-8\"><meta"
                                + " name=\"viewport\""
                                + " content=\"width=device-width,initial-scale=1\"><title>AETERN</title><style"
                                + " nonce=\""
                                + nonce
                                + "\">body{font:16px"
                                + " system-ui;background:#000;color:#fff;text-align:center;padding:64px"
                                + " 20px}p{line-height:1.6;color:#a1a1aa}</style>"
                                + "<h1>"
                                + title
                                + "</h1><p>"
                                + message
                                + "</p>"
                                + closeScript
                                + "</html>");
    }

    @PostMapping("/{provider}/complete")
    public ResponseEntity<?> complete(
            @PathVariable String provider,
            @Valid @RequestBody CompleteRequest request,
            @RequestHeader("X-Device-Id") String deviceId,
            HttpServletRequest http) {
        try {
            SocialProvider p = SocialLoginService.parseLoginProvider(provider);
            var result =
                    login.complete(
                            p, request.flowId(), request.verifier(), deviceId, clients.bind(http));
            return result == null ? noStore().body(new Pending(true)) : noStore().body(result);
        } catch (IllegalStateException ex) {
            throw new GlobalGatewayExceptionHandler.StatusException(
                    HttpStatus.SERVICE_UNAVAILABLE.value(), ex.getMessage());
        }
    }

    private static String buildCallbackUrl(HttpServletRequest http, SocialProvider provider) {
        String proto = http.getHeader("X-Forwarded-Proto");
        String host = http.getHeader("X-Forwarded-Host");
        String scheme = (proto != null && !proto.isBlank()) ? proto.split(",")[0].trim() : http.getScheme();
        String authority =
                (host != null && !host.isBlank())
                        ? host.split(",")[0].trim()
                        : http.getServerName()
                                + ((http.getServerPort() == 80 || http.getServerPort() == 443)
                                        ? ""
                                        : ":" + http.getServerPort());
        return scheme
                + "://"
                + authority
                + "/api/v1/auth/social/"
                + provider.name().toLowerCase(Locale.ROOT)
                + "/callback";
    }

    private static ResponseEntity.BodyBuilder noStore() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore());
    }

    public record StartRequest(String inviteCode) {}

    public record CompleteRequest(
            @Pattern(regexp = "[A-Za-z0-9_-]{43}") String flowId,
            @Pattern(regexp = "[A-Za-z0-9_-]{43}") String verifier) {}

    public record Pending(boolean pending) {}
}
