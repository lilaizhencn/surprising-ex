package com.surprising.gateway.provider.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.surprising.trading.api.utils.Guards;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.stereotype.Service;

/**
 * Resolves public IP addresses to human-readable geolocation labels (e.g., "中国 · 上海") with a
 * bounded in-memory cache and strict short timeout so security endpoints never block or fail.
 */
@Service
public class IpLocationService {
    private static final long HIT_TTL_MS = Duration.ofHours(24).toMillis();
    private static final long MISS_TTL_MS = Duration.ofMinutes(10).toMillis();
    private static final int MAX_CACHE_SIZE = 4096;

    private record CacheEntry(String location, long expiresAtMs) {}

    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http =
            HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis(1200))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();

    public Map<String, String> lookupAll(Collection<String> ips) {
        if (ips == null || ips.isEmpty()) return Map.of();
        Set<String> unique = new LinkedHashSet<>();
        for (String raw : ips) {
            if (!Guards.isBlank(raw)) {
                String trimmed = raw.trim();
                if (!isPrivateOrLoopback(trimmed)) unique.add(trimmed);
            }
        }
        if (unique.isEmpty()) return Map.of();

        Map<String, String> result = new HashMap<>();
        List<String> toFetch = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (String ip : unique) {
            CacheEntry entry = cache.get(ip);
            if (entry != null && entry.expiresAtMs() > now) {
                if (entry.location() != null) result.put(ip, entry.location());
            } else {
                toFetch.add(ip);
            }
        }
        if (toFetch.isEmpty()) return result;

        int limit = Math.min(toFetch.size(), 8);
        List<CompletableFuture<Map.Entry<String, String>>> futures = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            String ip = toFetch.get(i);
            futures.add(
                    CompletableFuture.supplyAsync(() -> Map.entry(ip, fetchAndCache(ip)))
                            .orTimeout(1800, TimeUnit.MILLISECONDS)
                            .exceptionally(ex -> Map.entry(ip, "")));
        }
        for (var future : futures) {
            try {
                var pair = future.join();
                if (!Guards.isBlank(pair.getValue())) {
                    result.put(pair.getKey(), pair.getValue());
                }
            } catch (Exception ignored) {
                // Best-effort geolocation lookup
            }
        }
        return result;
    }

    private String fetchAndCache(String ip) {
        String location = fetchLocation(ip);
        if (cache.size() >= MAX_CACHE_SIZE) {
            cache.clear();
        }
        long ttl = location != null ? HIT_TTL_MS : MISS_TTL_MS;
        cache.put(ip, new CacheEntry(location, System.currentTimeMillis() + ttl));
        return location == null ? "" : location;
    }

    private String fetchLocation(String ip) {
        try {
            String encoded = URLEncoder.encode(ip, StandardCharsets.UTF_8);
            HttpRequest request =
                    HttpRequest.newBuilder()
                            .uri(
                                    URI.create(
                                            "http://ip-api.com/json/"
                                                    + encoded
                                                    + "?lang=zh-CN&fields=status,country,regionName,city"))
                            .timeout(Duration.ofMillis(1400))
                            .GET()
                            .build();
            HttpResponse<String> response =
                    http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200 || Guards.isBlank(response.body())) return null;
            JsonNode root = mapper.readTree(response.body());
            if (!"success".equals(root.path("status").asText())) return null;
            String country = root.path("country").asText("").trim();
            String region = root.path("regionName").asText("").trim();
            String city = root.path("city").asText("").trim();
            List<String> parts = new ArrayList<>(3);
            if (!country.isEmpty()) parts.add(country);
            if (!region.isEmpty() && !region.equalsIgnoreCase(country)) parts.add(region);
            if (!city.isEmpty()
                    && !city.equalsIgnoreCase(region)
                    && !city.equalsIgnoreCase(country)) {
                parts.add(city);
            }
            return parts.isEmpty() ? null : String.join(" · ", parts);
        } catch (Exception ignored) {
            return null;
        }
    }

    static boolean isPrivateOrLoopback(String ip) {
        try {
            InetAddress addr = InetAddress.getByName(ip);
            if (addr.isAnyLocalAddress()
                    || addr.isLoopbackAddress()
                    || addr.isLinkLocalAddress()
                    || addr.isSiteLocalAddress()) {
                return true;
            }
            byte[] b = addr.getAddress();
            if (b.length == 4) {
                int b0 = b[0] & 0xFF;
                int b1 = b[1] & 0xFF;
                return b0 == 100 && b1 >= 64 && b1 <= 127;
            }
            if (b.length == 16) {
                return (b[0] & 0xFE) == 0xFC;
            }
            return false;
        } catch (Exception ex) {
            return true;
        }
    }
}
