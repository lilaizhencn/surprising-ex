package com.surprising.gateway.provider.auth;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.surprising.gateway.provider.auth.repository.GatewayApiKeyRepository;
import com.surprising.gateway.provider.auth.service.AuthService;
import com.surprising.gateway.provider.auth.service.GatewayApiKeyService;
import com.surprising.gateway.provider.auth.service.TotpService;
import com.surprising.gateway.provider.auth.support.ApiKeyRequestBinding;
import com.surprising.gateway.provider.config.GatewayProperties;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class GatewayApiKeyAuthenticationIpTest {
    final com.surprising.gateway.provider.auth.state.AuthStateFixture fixture =
            new com.surprising.gateway.provider.auth.state.AuthStateFixture();

    @Test
    void authenticatesUsingForwardedClientIpWhenPeerIsTrusted() {
        GatewayProperties properties = new GatewayProperties();
        properties.getSecurity().setTrustedProxyIpAllowlist(List.of("192.0.2.0/24"));
        TotpService totpService = new TotpService(properties);
        GatewayApiKeyRepository repository = mock(GatewayApiKeyRepository.class);
        GatewayApiKeyService service =
                new GatewayApiKeyService(
                        repository,
                        mock(AuthService.class),
                        totpService,
                        null,
                        properties,
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.auth.support
                                        .AuthClientMetadataBinding.class),
                        fixture.state);
        String apiKey = "sx_" + "a".repeat(24);
        GatewayApiKeyRepository.ApiKeyRecord record = record(totpService, apiKey, "10.8.0.0/16");
        fixture.putApiKey(record);
        MockHttpServletRequest request =
                signedRequest(service, apiKey, "192.0.2.10", "10.8.2.3", true);

        service.authenticate(new ApiKeyRequestBinding(properties).bind(request, null), "READ");
    }

    @Test
    void rejectsForwardedClientIpWhenPeerIsNotTrusted() {
        GatewayProperties properties = new GatewayProperties();
        properties.getSecurity().setTrustedProxyIpAllowlist(List.of("192.0.2.0/24"));
        TotpService totpService = new TotpService(properties);
        GatewayApiKeyRepository repository = mock(GatewayApiKeyRepository.class);
        GatewayApiKeyService service =
                new GatewayApiKeyService(
                        repository,
                        mock(AuthService.class),
                        totpService,
                        null,
                        properties,
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.auth.support
                                        .AuthClientMetadataBinding.class),
                        fixture.state);
        String apiKey = "sx_" + "b".repeat(24);
        GatewayApiKeyRepository.ApiKeyRecord record = record(totpService, apiKey, "10.8.0.0/16");
        fixture.putApiKey(record);
        MockHttpServletRequest request = signedRequest(service, apiKey, "203.0.113.10", "10.8.2.3");

        assertThatThrownBy(() ->
                        service.authenticate(
                                new ApiKeyRequestBinding(properties).bind(request, null), "READ"))
                .isInstanceOf(
                        com.surprising.gateway.provider.auth.exception.ApiKeyAccessBlockedException
                                .class)
                .hasMessage("api key IP address is not allowed");
    }

    @Test
    void rejectsSignedQueryWhenFormBodyIsChanged() {
        GatewayProperties properties = new GatewayProperties();
        TotpService totpService = new TotpService(properties);
        GatewayApiKeyRepository repository = mock(GatewayApiKeyRepository.class);
        GatewayApiKeyService service =
                new GatewayApiKeyService(
                        repository,
                        mock(AuthService.class),
                        totpService,
                        null,
                        properties,
                        org.mockito.Mockito.mock(
                                com.surprising.gateway.provider.auth.support
                                        .AuthClientMetadataBinding.class),
                        fixture.state);
        String apiKey = "sx_" + "c".repeat(24);
        GatewayApiKeyRepository.ApiKeyRecord record = record(totpService, apiKey, "");
        fixture.putApiKey(record);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v3/order");
        request.setRemoteAddr("203.0.113.10");
        request.addHeader("X-MBX-APIKEY", apiKey);
        String query = "timestamp=" + System.currentTimeMillis();
        String signedBody = "symbol=BTCUSDT&side=BUY";
        String signature = service.sign("secret", query + signedBody);
        request.setQueryString(query + "&signature=" + signature);
        request.addParameter("timestamp", query.substring("timestamp=".length()));
        request.addParameter("signature", signature);

        service.authenticate(
                new ApiKeyRequestBinding(properties)
                        .bind(request, signedBody.getBytes(StandardCharsets.UTF_8)),
                "READ");

        assertThatThrownBy(() ->
                        service.authenticate(
                                new ApiKeyRequestBinding(properties)
                                        .bind(
                                                request,
                                                "symbol=ETHUSDT&side=BUY"
                                                        .getBytes(StandardCharsets.UTF_8)),
                                "READ"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("invalid api signature");
    }

    private GatewayApiKeyRepository.ApiKeyRecord record(
            TotpService totpService, String apiKey, String allowlist) {
        return new GatewayApiKeyRepository.ApiKeyRecord(
                UUID.randomUUID(),
                42L,
                apiKey,
                totpService.encryptSecret("secret"),
                "test",
                "READ",
                allowlist,
                "ACTIVE",
                Instant.now(),
                null);
    }

    private MockHttpServletRequest signedRequest(
            GatewayApiKeyService service,
            String apiKey,
            String remoteAddress,
            String forwardedFor) {
        return signedRequest(service, apiKey, remoteAddress, forwardedFor, false);
    }

    private MockHttpServletRequest signedRequest(
            GatewayApiKeyService service,
            String apiKey,
            String remoteAddress,
            String forwardedFor,
            boolean uppercaseSignature) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v3/account");
        request.setRemoteAddr(remoteAddress);
        request.addHeader("X-MBX-APIKEY", apiKey);
        request.addHeader("X-Forwarded-For", forwardedFor);
        String query = "timestamp=" + System.currentTimeMillis();
        String signature = service.sign("secret", query);
        if (uppercaseSignature) {
            signature = signature.toUpperCase(Locale.ROOT);
        }
        request.setQueryString(query + "&signature=" + signature);
        request.addParameter("timestamp", query.substring("timestamp=".length()));
        request.addParameter("signature", signature);
        return request;
    }
}
