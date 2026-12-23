package com.surprising.gateway.provider.content.client;

import com.surprising.gateway.provider.client.R2StorageClient;
import com.surprising.gateway.provider.content.config.ContentMediaProperties;
import com.surprising.trading.api.utils.Guards;
import jakarta.annotation.PreDestroy;
import java.io.FileNotFoundException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpRequest.BodyPublishers;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class ContentR2Storage {
    public static final String PREFIX = "public/exchange/content/";
    private static final Pattern KEY =
            Pattern.compile(
                    Pattern.quote(PREFIX) + "[0-9a-f-]{36}\\.(jpg|png|gif|webp|mp3|m4a|wav|mp4)");
    private final R2StorageClient client;
    private final String publicBase;

    public ContentR2Storage(ContentMediaProperties properties) {
        URI base = URI.create(properties.publicBaseUrl());
        if (!"https".equals(base.getScheme())
                || !"ex-cdn.tokdou.com".equals(base.getHost())
                || base.getUserInfo() != null
                || base.getPort() != -1
                || !(base.getPath().isEmpty() || base.getPath().equals("/"))
                || base.getQuery() != null
                || base.getFragment() != null
                || !"surprising-ex-public".equals(properties.bucket()))
            throw new IllegalArgumentException("public content CDN configuration is incomplete");
        publicBase = properties.publicBaseUrl().replaceAll("/+$", "");
        if (!properties.enabled()) {
            client = null;
            return;
        }
        URI endpoint = URI.create(properties.endpoint());
        if (!"https".equals(endpoint.getScheme())
                || endpoint.getHost() == null
                || !endpoint.getHost().endsWith(".r2.cloudflarestorage.com")
                || Guards.isBlank(properties.accessKeyId())
                || Guards.isBlank(properties.secretAccessKey()))
            throw new IllegalArgumentException("public content R2 configuration is incomplete");
        client =
                new R2StorageClient(
                        endpoint,
                        properties.bucket(),
                        "us-east-1",
                        properties.accessKeyId(),
                        properties.secretAccessKey(),
                        Duration.ofSeconds(120),
                        Clock.systemUTC());
    }

    public void requireAvailable() {
        if (client == null)
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Article media upload is unavailable. Please try again later.");
    }

    public void put(String key, String type, Path path) {
        requireAvailable();
        requireKey(key);
        try {
            client.put(
                    key,
                    BodyPublishers.ofFile(path),
                    Map.of(
                            "content-type",
                            type,
                            "cache-control",
                            "public,max-age=31536000,immutable"));
        } catch (FileNotFoundException e) {
            throw new UncheckedIOException(e);
        }
    }

    public void delete(String key) {
        requireAvailable();
        requireKey(key);
        client.delete(key);
    }

    public URI publicUrl(String key) {
        requireKey(key);
        return URI.create(publicBase + "/" + key);
    }

    private void requireKey(String key) {
        Guards.rejectIf(key == null || !KEY.matcher(key).matches(), "invalid article media key");
    }

    @PreDestroy
    public void close() {
        if (client != null) client.close();
    }
}
