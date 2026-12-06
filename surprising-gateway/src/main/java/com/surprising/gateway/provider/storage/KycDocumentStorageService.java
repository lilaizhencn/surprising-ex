package com.surprising.gateway.provider.storage;

import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.gateway.provider.exception.GatewayExceptions.*;
import com.surprising.trading.api.utils.Guards;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public class KycDocumentStorageService {
    private static final java.util.regex.Pattern S3_BUCKET_NAME =
            java.util.regex.Pattern.compile("[A-Za-z0-9.-]{3,63}");
    private static final java.util.regex.Pattern S3_OBJECT_KEY =
            java.util.regex.Pattern.compile("[A-Za-z0-9._/-]{1,240}");
    private static final DateTimeFormatter AWS_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter AWS_DAY =
            DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
    private final GatewayProperties properties;
    private final HttpClient httpClient;

    public KycDocumentStorageService(GatewayProperties properties) {
        this(
                properties,
                HttpClient.newBuilder()
                        .connectTimeout(properties.getHttpClient().getConnectTimeout())
                        .build());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public KycDocumentStorageService(GatewayProperties properties, HttpClient httpClient) {
        this.properties = properties;
        this.httpClient = httpClient;
    }

    public void ensureEnabled() {
        if (!properties.getKycDocuments().isEnabled()) {
            throw new KycDocumentStorageUnavailableException("KYC document storage is not enabled");
        }
    }

    public void store(String objectKey, byte[] content, String contentType) {
        ensureEnabled();
        GatewayProperties.KycDocuments config = properties.getKycDocuments();
        if ("filesystem".equals(config.getType())) {
            storeFilesystem(config, objectKey, content);
            return;
        }
        if (!"s3".equals(config.getType())) {
            throw new KycDocumentStorageUnavailableException(
                    "unsupported KYC document storage type");
        }
        request("PUT", objectKey, content, contentType);
    }

    public byte[] read(String objectKey) {
        ensureEnabled();
        GatewayProperties.KycDocuments config = properties.getKycDocuments();
        if ("filesystem".equals(config.getType())) {
            try {
                return Files.readAllBytes(filesystemPath(config, objectKey));
            } catch (IOException ex) {
                throw new KycDocumentStorageException("KYC document read failed", ex);
            }
        }
        if (!"s3".equals(config.getType())) {
            throw new KycDocumentStorageUnavailableException(
                    "unsupported KYC document storage type");
        }
        return request("GET", objectKey, new byte[0], null);
    }

    public void delete(String objectKey) {
        if (!properties.getKycDocuments().isEnabled()) {
            return;
        }
        GatewayProperties.KycDocuments config = properties.getKycDocuments();
        if ("filesystem".equals(config.getType())) {
            try {
                Files.deleteIfExists(filesystemPath(config, objectKey));
            } catch (IOException ex) {
                throw new KycDocumentStorageException("KYC document cleanup failed", ex);
            }
            return;
        }
        if ("s3".equals(config.getType())) {
            request("DELETE", objectKey, new byte[0], null);
            return;
        }
        throw new KycDocumentStorageUnavailableException("unsupported KYC document storage type");
    }

    private void storeFilesystem(
            GatewayProperties.KycDocuments config, String objectKey, byte[] content) {
        try {
            Path path = filesystemPath(config, objectKey);
            Files.createDirectories(path.getParent());
            // 完整写入后再原子建立最终文件名；进程中断不能留下可被重试误认的半份文件。
            Path temporary = Files.createTempFile(path.getParent(), ".upload-", ".tmp");
            try {
                Files.write(
                        temporary,
                        content,
                        StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE);
                Files.createLink(path, temporary);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException ex) {
            throw new KycDocumentStorageException("KYC document write failed", ex);
        }
    }

    private Path filesystemPath(GatewayProperties.KycDocuments config, String objectKey) {
        if (objectKey == null
                || objectKey.contains("..")
                || !objectKey.matches("[A-Za-z0-9._/-]{1,240}")) {
            throw new IllegalArgumentException("invalid KYC document object key");
        }
        Path root = Path.of(config.getRootPath()).toAbsolutePath().normalize();
        Path path = root.resolve(objectKey).normalize();
        Guards.rejectIf(!path.startsWith(root), "invalid KYC document object key");
        return path;
    }

    private byte[] request(String method, String objectKey, byte[] body, String contentType) {
        GatewayProperties.KycDocuments config = properties.getKycDocuments();
        validateS3(config, objectKey);
        URI uri = objectUri(config, objectKey);
        String payloadHash = sha256(body);
        Instant now = Instant.now();
        String timestamp = AWS_DATE.format(now);
        String day = AWS_DAY.format(now);
        String host = uri.getHost() + (uri.getPort() > 0 ? ":" + uri.getPort() : "");
        String canonicalHeaders =
                "host:"
                        + host
                        + "\n"
                        + "x-amz-content-sha256:"
                        + payloadHash
                        + "\n"
                        + "x-amz-date:"
                        + timestamp
                        + "\n";
        String signedHeaders = "host;x-amz-content-sha256;x-amz-date";
        String canonicalRequest =
                method
                        + "\n"
                        + uri.getRawPath()
                        + "\n\n"
                        + canonicalHeaders
                        + "\n"
                        + signedHeaders
                        + "\n"
                        + payloadHash;
        String scope = day + "/" + config.getRegion() + "/s3/aws4_request";
        String credential = config.getAccessKey() + "/" + scope;
        String signature =
                hmacHex(
                        signingKey(config.getSecretKey(), day, config.getRegion(), "s3"),
                        "AWS4-HMAC-SHA256\n"
                                + timestamp
                                + "\n"
                                + scope
                                + "\n"
                                + sha256(canonicalRequest.getBytes(StandardCharsets.UTF_8)));
        HttpRequest.Builder builder =
                HttpRequest.newBuilder(uri)
                        .timeout(properties.getHttpClient().getReadTimeout())
                        .header("x-amz-content-sha256", payloadHash)
                        .header("x-amz-date", timestamp)
                        .header(
                                "Authorization",
                                "AWS4-HMAC-SHA256 Credential="
                                        + credential
                                        + ", SignedHeaders="
                                        + signedHeaders
                                        + ", Signature="
                                        + signature);
        if (Guards.hasText(contentType)) {
            builder.header("Content-Type", contentType);
        }
        try {
            HttpResponse<byte[]> response =
                    httpClient.send(
                            builder.method(method, HttpRequest.BodyPublishers.ofByteArray(body))
                                    .build(),
                            HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new KycDocumentStorageException(
                        "KYC document storage request failed: " + response.statusCode());
            }
            return response.body();
        } catch (IOException ex) {
            throw new KycDocumentStorageException("KYC document storage request failed", ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new KycDocumentStorageException("KYC document storage request interrupted", ex);
        }
    }

    private void validateS3(GatewayProperties.KycDocuments config, String objectKey) {
        if (config.getEndpoint().isBlank()
                || config.getBucket().isBlank()
                || config.getAccessKey().isBlank()
                || config.getSecretKey().isBlank()) {
            throw new KycDocumentStorageUnavailableException(
                    "KYC S3 storage configuration is incomplete");
        }
        URI endpoint = URI.create(config.getEndpoint());
        if (!"http".equalsIgnoreCase(endpoint.getScheme())
                && !"https".equalsIgnoreCase(endpoint.getScheme())) {
            throw new KycDocumentStorageUnavailableException(
                    "KYC S3 endpoint must use HTTP or HTTPS");
        }
        if (endpoint.getHost() == null
                || endpoint.getRawQuery() != null
                || endpoint.getRawFragment() != null
                || !S3_BUCKET_NAME.matcher(config.getBucket()).matches()
                || objectKey == null
                || objectKey.contains("..")
                || !S3_OBJECT_KEY.matcher(objectKey).matches()) {
            throw new KycDocumentStorageUnavailableException(
                    "KYC S3 storage configuration is invalid");
        }
    }

    private URI objectUri(GatewayProperties.KycDocuments config, String objectKey) {
        String basePath = URI.create(config.getEndpoint()).getRawPath();
        String trimmedPath =
                basePath == null
                        ? ""
                        : (basePath.endsWith("/")
                                ? basePath.substring(0, basePath.length() - 1)
                                : basePath);
        String path = trimmedPath + "/" + config.getBucket() + "/" + objectKey;
        URI endpoint = URI.create(config.getEndpoint());
        return URI.create(endpoint.getScheme() + "://" + endpoint.getRawAuthority() + path);
    }

    private byte[] signingKey(String secret, String day, String region, String service) {
        byte[] dateKey = hmac("AWS4" + secret, day);
        byte[] regionKey = hmac(dateKey, region);
        byte[] serviceKey = hmac(regionKey, service);
        return hmac(serviceKey, "aws4_request");
    }

    private byte[] hmac(String key, String value) {
        return hmac(key.getBytes(StandardCharsets.UTF_8), value);
    }

    private byte[] hmac(byte[] key, String value) {
        return com.surprising.gateway.provider.support.Sha256Digests.hmacSha256(
                key, value.getBytes(StandardCharsets.UTF_8));
    }

    private String hmacHex(byte[] key, String value) {
        return HexFormat.of().formatHex(hmac(key, value));
    }

    private String sha256(byte[] value) {
        return com.surprising.gateway.provider.support.Sha256Digests.hex(value);
    }

    public static String objectKey(String prefix, long userId, String extension) {
        String normalizedPrefix = Guards.isBlank(prefix) ? "kyc" : prefix;
        if (!normalizedPrefix.matches("[A-Za-z0-9/_-]{1,80}")
                || userId <= 0
                || !extension.matches("\\.[a-z]{2,4}")) {
            throw new IllegalArgumentException("invalid KYC document object key components");
        }
        return normalizedPrefix
                + "/"
                + userId
                + "/"
                + UUID.randomUUID()
                + extension.toLowerCase(Locale.ROOT);
    }
}
