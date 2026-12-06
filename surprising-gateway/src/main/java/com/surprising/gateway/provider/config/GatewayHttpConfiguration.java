package com.surprising.gateway.provider.config;

import com.surprising.gateway.provider.auth.service.AuthService;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.*;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.web.client.RestClient;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;

@Configuration
public class GatewayHttpConfiguration {
    private static final JsonMapper CUSTODY_FALLBACK_MAPPER =
            JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    @Bean
    public WebMvcConfigurer currentUserWebMvcConfigurer(
            ObjectProvider<AuthService> authServiceProvider) {
        return new WebMvcConfigurer() {
            @Override
            public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
                resolvers.add(new CurrentUserArgumentResolver(authServiceProvider));
            }
        };
    }

    @Bean
    @Primary
    public HttpClient gatewayHttpClient(GatewayProperties properties) {
        return HttpClient.newBuilder()
                .connectTimeout(properties.getHttpClient().getConnectTimeout())
                .build();
    }

    @Bean
    @Primary
    public RestClient gatewayRestClient(
            GatewayProperties properties, HttpClient gatewayHttpClient) {
        return restClient(gatewayHttpClient, properties.getHttpClient().getReadTimeout()).build();
    }

    public RestClient.Builder custodyWalletRestClientBuilder(
            GatewayProperties properties, HttpClient gatewayHttpClient) {
        return custodyWalletRestClientBuilder(
                properties, gatewayHttpClient, (ObjectProvider<ObjectMapper>) null);
    }

    @Bean(name = "custodyWalletRestClient")
    @Qualifier("custodyWalletRestClient")
    public RestClient custodyWalletRestClient(
            GatewayProperties properties,
            HttpClient gatewayHttpClient,
            ObjectProvider<ObjectMapper> objectMapperProvider) {
        return custodyWalletRestClientBuilder(properties, gatewayHttpClient, objectMapperProvider)
                .build();
    }

    public RestClient.Builder custodyWalletRestClientBuilder(
            GatewayProperties properties,
            HttpClient gatewayHttpClient,
            ObjectProvider<ObjectMapper> objectMapperProvider) {
        ObjectMapper springMapper =
                objectMapperProvider == null ? null : objectMapperProvider.getIfAvailable();
        JsonMapper mapper =
                springMapper instanceof JsonMapper jm
                                && jm.isEnabled(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                        ? jm
                        : CUSTODY_FALLBACK_MAPPER;
        return restClient(gatewayHttpClient, properties.getCustodyWallet().getRequestTimeout())
                .configureMessageConverters(
                        c -> c.withJsonConverter(new JacksonJsonHttpMessageConverter(mapper)));
    }

    private RestClient.Builder restClient(HttpClient httpClient, Duration readTimeout) {
        return RestClient.builder()
                .requestFactory(requestFactory(httpClient, readTimeout))
                .defaultStatusHandler(status -> false, (req, res) -> {});
    }

    JdkClientHttpRequestFactory requestFactory(HttpClient httpClient, Duration readTimeout) {
        var f = new JdkClientHttpRequestFactory(httpClient);
        f.setReadTimeout(readTimeout);
        return f;
    }
}
