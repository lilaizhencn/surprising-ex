package com.surprising.gateway.provider.auth.controller;

import com.surprising.gateway.provider.auth.model.CurrentUser;
import com.surprising.gateway.provider.auth.repository.UserPreferenceRepository;
import java.time.Instant;
import java.util.Set;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** 用户跨设备语言与计价法币偏好接口。 */
@RestController
@RequestMapping("/api/v1/auth/preferences")
public class UserPreferenceController {
    private static final Set<String> ALLOWED_LANGUAGES =
            Set.of(
                    "en", "zh", "zh-CN", "zh-TW", "ja", "ko", "es", "fr", "de", "pt", "ru", "ar",
                    "hi", "vi");
    private static final Set<String> ALLOWED_CURRENCIES =
            Set.of("USD", "CNY", "EUR", "HKD", "JPY", "GBP", "KRW", "SGD");

    public record PreferenceUpdateRequest(String language, String currency) {}

    public record PreferenceResponse(String language, String currency) {}

    private final UserPreferenceRepository repository;

    public UserPreferenceController(UserPreferenceRepository repository) {
        this.repository = repository;
    }

    @GetMapping
    public ResponseEntity<PreferenceResponse> get(@CurrentUser long userId) {
        var prefs = repository.find(userId);
        var body =
                prefs.map(p -> new PreferenceResponse(p.language(), p.currency()))
                        .orElse(new PreferenceResponse(null, null));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @PutMapping
    public ResponseEntity<PreferenceResponse> update(
            @CurrentUser long userId, @RequestBody PreferenceUpdateRequest request) {
        String lang = normalize(request == null ? null : request.language());
        String curr = normalize(request == null ? null : request.currency());
        if (lang != null && !ALLOWED_LANGUAGES.contains(lang)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "unsupported language");
        }
        if (curr != null) {
            curr = curr.toUpperCase(java.util.Locale.ROOT);
            if (!ALLOWED_CURRENCIES.contains(curr)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "unsupported currency");
            }
        }
        if (lang == null && curr == null) {
            return get(userId);
        }
        var saved = repository.upsert(userId, lang, curr, Instant.now());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(new PreferenceResponse(saved.language(), saved.currency()));
    }

    private static String normalize(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
