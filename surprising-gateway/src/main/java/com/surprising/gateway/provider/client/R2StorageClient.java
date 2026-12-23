package com.surprising.gateway.provider.client;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.surprising.gateway.provider.support.Sha256Digests;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import org.springframework.web.util.UriUtils;

/** Path-style R2 requests. Each client is bound to one bucket and its own credentials. */
public final class R2StorageClient implements AutoCloseable {
    private static final String ALGORITHM = "AWS4-HMAC-SHA256";
    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.ROOT)
                    .withZone(ZoneOffset.UTC);
    private final URI endpoint;
    private final String bucket;
    private final String region;
    private final String accessKey;
    private final String secret;
    private final Duration timeout;
    private final Clock clock;
    private final HttpClient http;

    public R2StorageClient(
            URI endpoint,
            String bucket,
            String region,
            String accessKey,
            String secret,
            Duration timeout,
            Clock clock) {
        if (endpoint.getHost() == null
                || endpoint.getUserInfo() != null
                || endpoint.getRawQuery() != null
                || endpoint.getRawFragment() != null
                || region == null
                || region.isBlank()) {
            throw new IllegalArgumentException("Invalid R2 configuration");
        }
        this.endpoint = endpoint;
        this.bucket = bucket;
        this.region = region;
        this.accessKey = accessKey;
        this.secret = secret;
        this.timeout = timeout;
        this.clock = clock;
        this.http =
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(10))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
    }

    public void put(String key, HttpRequest.BodyPublisher body, Map<String, String> headers) {
        send(request("PUT", key, body, headers), BodyHandlers.discarding());
    }

    public byte[] get(String key, int maxBytes) {
        return send(
                request("GET", key, BodyPublishers.noBody(), Map.of()),
                BodyHandlers.limiting(BodyHandlers.ofByteArray(), maxBytes));
    }

    public void delete(String key) {
        send(request("DELETE", key, BodyPublishers.noBody(), Map.of()), BodyHandlers.discarding());
    }

    public record PresignedPut(URI url, Instant expiresAt) {}

    public PresignedPut presignPut(String key, Map<String, String> headers, int seconds) {
        Instant now = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        String date = TIMESTAMP.format(now);
        var signed = signedHeaders(headers);
        String query =
                "X-Amz-Algorithm="
                        + ALGORITHM
                        + "&X-Amz-Credential="
                        + UriUtils.encode(credential(date), UTF_8)
                        + "&X-Amz-Date="
                        + date
                        + "&X-Amz-Expires="
                        + seconds
                        + "&X-Amz-SignedHeaders="
                        + UriUtils.encode(String.join(";", signed.keySet()), UTF_8);
        URI uri = objectUri(key);
        String signature = signature("PUT", uri, query, signed, date, "UNSIGNED-PAYLOAD");
        return new PresignedPut(
                URI.create(uri + "?" + query + "&X-Amz-Signature=" + signature),
                now.plusSeconds(seconds));
    }

    HttpRequest request(
            String method,
            String key,
            HttpRequest.BodyPublisher body,
            Map<String, String> headers) {
        URI uri = objectUri(key);
        String date = TIMESTAMP.format(clock.instant());
        // Stream files directly over HTTPS without buffering or a second read.
        String payload = method.equals("PUT") ? "UNSIGNED-PAYLOAD" : Sha256Digests.hex("");
        var signed = signedHeaders(headers);
        signed.put("x-amz-date", date);
        signed.put("x-amz-content-sha256", payload);
        String authorization =
                ALGORITHM
                        + " Credential="
                        + credential(date)
                        + ", SignedHeaders="
                        + String.join(";", signed.keySet())
                        + ", Signature="
                        + signature(method, uri, "", signed, date, payload);
        var builder =
                HttpRequest.newBuilder(uri)
                        .timeout(timeout)
                        .method(method, body)
                        .header("Authorization", authorization);
        signed.remove("host");
        signed.forEach(builder::header);
        return builder.build();
    }

    private URI objectUri(String key) {
        return URI.create(
                endpoint.toASCIIString().replaceFirst("/+$", "")
                        + "/"
                        + bucket
                        + "/"
                        + UriUtils.encode(key, UTF_8).replace("%2F", "/"));
    }

    private SortedMap<String, String> signedHeaders(Map<String, String> headers) {
        var signed = new TreeMap<String, String>();
        headers.forEach((name, value) ->
                signed.put(name.toLowerCase(Locale.ROOT), value.trim().replaceAll("[ \\t]+", " ")));
        int port = endpoint.getPort();
        boolean standard = port == -1 || port == ("https".equals(endpoint.getScheme()) ? 443 : 80);
        signed.put("host", standard ? endpoint.getHost() : endpoint.getRawAuthority());
        return signed;
    }

    private String scope(String date) {
        return date.substring(0, 8) + "/" + region + "/s3/aws4_request";
    }

    private String credential(String date) {
        return accessKey + "/" + scope(date);
    }

    private String signature(
            String method,
            URI uri,
            String query,
            SortedMap<String, String> headers,
            String date,
            String payload) {
        var canonical =
                new StringBuilder(method)
                        .append('\n')
                        .append(uri.getRawPath())
                        .append('\n')
                        .append(query)
                        .append('\n');
        headers.forEach(
                (name, value) -> canonical.append(name).append(':').append(value).append('\n'));
        canonical
                .append('\n')
                .append(String.join(";", headers.keySet()))
                .append('\n')
                .append(payload);
        String toSign =
                ALGORITHM
                        + "\n"
                        + date
                        + "\n"
                        + scope(date)
                        + "\n"
                        + Sha256Digests.hex(canonical.toString());
        byte[] key = ("AWS4" + secret).getBytes(UTF_8);
        for (String part : List.of(date.substring(0, 8), region, "s3", "aws4_request")) {
            key = Sha256Digests.hmacSha256(key, part.getBytes(UTF_8));
        }
        return Sha256Digests.hmacSha256Hex(key, toSign.getBytes(UTF_8));
    }

    private <T> T send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
        try {
            var response = http.send(request, handler);
            if (response.statusCode() / 100 != 2) {
                throw new IllegalStateException(
                        "R2 " + request.method() + " failed: HTTP " + response.statusCode());
            }
            return response.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("R2 request interrupted", e);
        } catch (IOException e) {
            throw new UncheckedIOException("R2 request failed", e);
        }
    }

    @Override
    public void close() {
        http.close();
    }
}
