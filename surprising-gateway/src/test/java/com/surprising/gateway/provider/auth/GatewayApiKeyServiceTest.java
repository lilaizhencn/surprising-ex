package com.surprising.gateway.provider.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.surprising.gateway.provider.auth.service.GatewayApiKeyService;
import com.surprising.gateway.provider.auth.service.TotpService;
import com.surprising.gateway.provider.auth.support.ApiKeyRequestBinding;
import com.surprising.gateway.provider.auth.utils.ApiSignatureFormats;
import com.surprising.gateway.provider.config.GatewayProperties;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class GatewayApiKeyServiceTest {
    final com.surprising.gateway.provider.auth.state.AuthStateFixture fixture =
            new com.surprising.gateway.provider.auth.state.AuthStateFixture();

    private final GatewayApiKeyService service =
            new GatewayApiKeyService(
                    null,
                    null,
                    new TotpService(new GatewayProperties()),
                    null,
                    new com.surprising.gateway.provider.config.GatewayProperties(),
                    org.mockito.Mockito.mock(
                            com.surprising.gateway.provider.auth.support.AuthClientMetadataBinding
                                    .class),
                    fixture.state);

    @Test
    void removesOnlySignatureFromBinanceCanonicalQuery() {
        assertThat(
                        ApiSignatureFormats.canonicalQuery(
                                "symbol=BTCUSDT&timestamp=123&signature=abc&recvWindow=5000"))
                .isEqualTo("symbol=BTCUSDT&timestamp=123&recvWindow=5000");
    }

    @Test
    void preservesBinanceRawQueryOrderAndEncoding() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v3/order");
        request.setQueryString("timestamp=123&symbol=BTC%2FUSDT&signature=abc");

        assertThat(new ApiKeyRequestBinding(new GatewayProperties()).canonicalQuery(request))
                .isEqualTo("timestamp=123&symbol=BTC%2FUSDT");
    }

    @Test
    void combinesBinanceQueryAndFormBodyForSigning() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v3/order");
        request.setQueryString("timestamp=123&signature=abc");

        assertThat(
                        new ApiKeyRequestBinding(new GatewayProperties())
                                .canonicalQuery(
                                        request,
                                        "symbol=BTCUSDT&side=BUY".getBytes(StandardCharsets.UTF_8)))
                .isEqualTo("timestamp=123symbol=BTCUSDT&side=BUY");
    }

    @Test
    void usesDeterministicParametersWhenRawQueryIsAbsent() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v3/order");
        request.addParameter("timestamp", "123");
        request.addParameter("symbol", "BTCUSDT");
        request.addParameter("signature", "abc");

        assertThat(new ApiKeyRequestBinding(new GatewayProperties()).canonicalQuery(request))
                .isEqualTo("symbol=BTCUSDT&timestamp=123");
    }

    @Test
    void producesLowercaseHexHmacSignature() {
        assertThat(service.sign("secret", "timestamp=123"))
                .isEqualTo("529760a2684af7ea9530e633ceedba2fbb63f4d9247b1507c3a89cbff9de3239");
    }

    @Test
    void bindsApiSignatureToMethodPathAndAllParameters() {
        assertThat(
                        ApiSignatureFormats.canonicalRequest(
                                "POST",
                                "/sapi/v1/capital/withdraw/apply",
                                Map.of(
                                        "coin", new String[] {"USDT"},
                                        "amount", new String[] {"1.25"},
                                        "signature", new String[] {"ignored"},
                                        "timestamp", new String[] {"123"}),
                                null))
                .isEqualTo(
                        "POST\n"
                            + "/sapi/v1/capital/withdraw/apply\n"
                            + "amount=1.25&coin=USDT&timestamp=123\n"
                            + "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
    }

    @Test
    void normalizesAndValidatesIpAllowlist() {
        assertThat(
                        new ApiKeyRequestBinding(new GatewayProperties())
                                .normalizeIpAllowlist(
                                        List.of("203.0.113.10", "203.0.113.0/24", "203.0.113.10")))
                .isEqualTo("203.0.113.10,203.0.113.0/24");
    }

    @Test
    void rejectsHostNamesInIpAllowlist() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        new ApiKeyRequestBinding(new GatewayProperties())
                                .normalizeIpAllowlist(List.of("api.example.com")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
