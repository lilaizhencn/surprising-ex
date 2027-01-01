package com.surprising.gateway.provider.social;

import com.surprising.gateway.provider.auth.model.CurrentUser;
import com.surprising.gateway.provider.social.SocialBindingModels.*;
import java.net.URI;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/user/social-bindings")
@RequiredArgsConstructor
public class SocialBindingController {
    private final SocialBindingService service;

    public record GoogleCompleteRequest(String credential, String nonce, String platform) {}

    @GetMapping
    public Map<String, Object> list(@CurrentUser long userId) {
        List<SocialProviderView> providers = service.listBindings(userId);
        return Map.of("providers", providers);
    }

    @PostMapping("/{provider}/start")
    public StartBindResponse start(
            @CurrentUser long userId, @PathVariable("provider") String provider) {
        return service.startBind(userId, SocialProvider.parse(provider));
    }

    @PostMapping("/google/complete")
    public SocialProviderView completeGoogle(
            @CurrentUser long userId, @RequestBody GoogleCompleteRequest request) {
        return service.completeGoogleBind(
                userId, request.credential(), request.nonce(), request.platform());
    }

    @GetMapping("/{provider}/callback")
    public ResponseEntity<Void> callback(
            @PathVariable("provider") String provider,
            @RequestParam(value = "code", required = false) String code,
            @RequestParam(value = "state", required = false) String state) {
        String redirect =
                service.completeOAuthCallback(SocialProvider.parse(provider), code, state);
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(redirect)).build();
    }

    @DeleteMapping("/{provider}")
    public Map<String, Object> unbind(
            @CurrentUser long userId, @PathVariable("provider") String provider) {
        service.unbind(userId, SocialProvider.parse(provider));
        return Map.of("unbound", true, "provider", SocialProvider.parse(provider).name());
    }
}
