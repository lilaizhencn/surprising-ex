package com.surprising.gateway.provider.auth.client;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.trading.api.utils.Guards;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.*;

@Component
public class VeriffKycProvider implements KycProvider {
    private final GatewayProperties properties;
    private final ObjectMapper mapper;
    private final HttpClient http;

    public VeriffKycProvider(GatewayProperties properties, ObjectMapper mapper) {
        this(
                properties,
                mapper,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
    }

    @Autowired
    public VeriffKycProvider(GatewayProperties properties, ObjectMapper mapper, HttpClient http) {
        this.properties = properties;
        this.mapper = mapper;
        this.http = http;
    }

    @Override
    public String code() {
        return "VERIFF";
    }

    @Override
    public KycProviderSession start(
            long userId, KycSubmissionRequest request, List<KycDocument> documents) {
        var config = properties.getKyc();
        if (config.isSimulationEnabled())
            return new KycProviderSession(
                    code(),
                    "SIM-VERIFF-" + userId + "-" + Instant.now().toEpochMilli(),
                    null,
                    null,
                    "PENDING",
                    true);
        var veriff = config.getVeriff();
        try {
            Map<String, Object> verification = new java.util.LinkedHashMap<>();
            verification.put("vendorData", Long.toString(userId));
            verification.put("endUserId", Long.toString(userId));
            verification.put("person", Map.of("nationality", request.country()));
            if (Guards.hasText(veriff.getCallbackUrl()))
                verification.put("callback", veriff.getCallbackUrl());
            byte[] payload = mapper.writeValueAsBytes(Map.of("verification", verification));
            HttpRequest req =
                    HttpRequest.newBuilder(URI.create(veriff.getBaseUrl() + "/v1/sessions"))
                            .timeout(Duration.ofSeconds(15))
                            .header("X-AUTH-CLIENT", veriff.getApiKey())
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                            .build();
            HttpResponse<byte[]> response = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            Guards.rejectStateIf(
                    response.statusCode() < 200 || response.statusCode() >= 300,
                    () -> "Veriff returned HTTP " + response.statusCode());
            JsonNode root = mapper.readTree(response.body()).path("verification");
            String id = root.path("id").asString("");
            String url = root.path("url").asString("");
            Guards.rejectStateIf(
                    id.isBlank() || url.isBlank(), "Veriff did not return a session id and URL");
            return new KycProviderSession(code(), id, null, url, "PENDING", false);
        } catch (Exception ex) {
            throw new IllegalStateException("Veriff session creation failed", ex);
        }
    }

    @Override
    public Optional<KycProviderResult> verifyCallback(Map<String, String> headers, byte[] body) {
        if (properties.getKyc().isSimulationEnabled()) return Optional.empty();
        var conf = properties.getKyc().getVeriff();
        String client = SumsubKycProvider.header(headers, "x-auth-client");
        String signature = SumsubKycProvider.header(headers, "x-hmac-signature");
        Guards.rejectIf(
                !SumsubKycProvider.constantTimeEquals(client, conf.getApiKey())
                        || !SumsubKycProvider.constantTimeEquals(
                                signature,
                                SumsubKycProvider.hmac(conf.getSharedSecret(), "HmacSHA256", body)),
                "invalid Veriff webhook signature");
        try {
            JsonNode root = mapper.readTree(body);
            JsonNode verification = root.path("verification");
            String providerStatus =
                    verification.path("status").asString(root.path("status").asString(""));
            String status =
                    switch (providerStatus.toLowerCase()) {
                        case "approved" -> "VERIFIED";
                        case "declined", "resubmission_requested" -> "REJECTED";
                        case "expired", "abandoned" -> "EXPIRED";
                        case "review" -> "PENDING";
                        default ->
                                throw new IllegalArgumentException(
                                        "unknown Veriff verification status");
                    };
            String reference = verification.path("id").asString("");
            String user =
                    verification
                            .path("vendorData")
                            .asString(verification.path("endUserId").asString(""));
            String reason = verification.path("reason").asString("");
            String until = verification.path("document").path("validUntil").asString("");
            Instant expiry =
                    until.isBlank()
                            ? null
                            : java.time.LocalDate.parse(until)
                                    .plusDays(1)
                                    .atStartOfDay(java.time.ZoneOffset.UTC)
                                    .toInstant();
            return Optional.of(
                    new KycProviderResult(
                            reference,
                            user,
                            SumsubKycProvider.sha256(body),
                            status,
                            reason.isBlank() ? null : reason,
                            Instant.parse(verification.path("decisionTime").asString("")),
                            null,
                            expiry));
        } catch (Exception ex) {
            throw new IllegalArgumentException("invalid Veriff webhook body", ex);
        }
    }

    @Override
    public KycProviderSession refreshSession(KycProfile profile, String redirectUrl) {
        URI uri = redirectUrl == null ? null : URI.create(redirectUrl);
        Guards.rejectStateIf(
                uri == null || !"https".equals(uri.getScheme()) || uri.getHost() == null,
                "the Veriff verification session cannot be resumed");
        return new KycProviderSession(
                code(), profile.providerReference(), null, redirectUrl, "PENDING", false);
    }
}
