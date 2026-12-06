package com.surprising.gateway.provider.auth.client;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.trading.api.utils.Guards;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

@Component
public class KycProviderRegistry {
    private final Map<String, KycProvider> providers;
    private final GatewayProperties properties;

    public KycProviderRegistry(List<KycProvider> providers, GatewayProperties properties) {
        this.properties = properties;
        this.providers =
                providers.stream()
                        .collect(
                                Collectors.toUnmodifiableMap(
                                        provider -> normalize(provider.code()),
                                        Function.identity()));
    }

    public KycProviderSession start(
            long userId, KycSubmissionRequest request, List<KycDocument> documents) {
        Guards.rejectIf(
                !verificationOptions()
                        .contains(
                                new KycVerificationOption(
                                        request.applicantType(), request.kycLevel())),
                "the requested KYC applicant type and level are not supported by the configured"
                        + " provider");
        KycProvider provider = providers.get(normalize(properties.getKyc().getProvider()));
        Guards.requireNonNull(
                provider, "KYC provider is not configured: " + properties.getKyc().getProvider());
        return provider.start(userId, request, documents);
    }

    public Optional<KycProviderResult> verifyCallback(
            String providerCode, Map<String, String> headers, byte[] body) {
        KycProvider provider = providers.get(normalize(providerCode));
        Guards.requireNonNull(provider, "KYC provider is not configured: " + providerCode);
        return provider.verifyCallback(headers, body);
    }

    public String selectedProvider() {
        return normalize(properties.getKyc().getProvider());
    }

    public boolean simulationEnabled() {
        return properties.getKyc().isSimulationEnabled();
    }

    public java.time.Duration verificationValidity() {
        return properties.getKyc().getValidity();
    }

    public List<KycVerificationOption> verificationOptions() {
        return java.util.stream.Stream.of("INDIVIDUAL", "BUSINESS")
                .flatMap(applicant ->
                        java.util.stream.Stream.of("BASIC", "STANDARD", "ENHANCED")
                                .map(level -> new KycVerificationOption(applicant, level)))
                .filter(option ->
                        switch (selectedProvider()) {
                            case "SELF" -> true;
                            case "SUMSUB" -> {
                                String level =
                                        properties
                                                .getKyc()
                                                .getSumsub()
                                                .getLevelNames()
                                                .get(
                                                        option.applicantType()
                                                                + "_"
                                                                + option.kycLevel());
                                yield Guards.hasText(level);
                            }
                            case "VERIFF" ->
                                    "INDIVIDUAL".equals(option.applicantType())
                                            && properties
                                                    .getKyc()
                                                    .getVeriff()
                                                    .getKycLevel()
                                                    .equals(option.kycLevel());
                            default -> false;
                        })
                .toList();
    }

    public KycProviderSession refreshSession(KycProfile profile, String redirectUrl) {
        Guards.rejectStateIf(simulationEnabled(), "KYC simulation does not issue provider tokens");
        KycProvider provider = providers.get(normalize(profile.provider()));
        Guards.requireNonNull(provider, "KYC provider is not configured: " + profile.provider());
        return provider.refreshSession(profile, redirectUrl);
    }

    public void requireCallbackLevel(KycProfile profile, KycProviderResult result) {
        Guards.rejectIf(
                "SUMSUB".equals(profile.provider())
                        && !simulationEnabled()
                        && !properties
                                .getKyc()
                                .getSumsub()
                                .levelName(profile.applicantType(), profile.kycLevel())
                                .equals(result.levelName()),
                "KYC callback does not match the requested verification level");
    }

    public KycProviderSession simulationSession(long userId) {
        Guards.rejectStateIf(!simulationEnabled(), "KYC simulation is disabled");
        return new KycProviderSession(
                selectedProvider(),
                "SIM-" + selectedProvider() + "-" + userId,
                null,
                null,
                "PENDING",
                true);
    }

    private static String normalize(String code) {
        return code == null ? "SELF" : code.trim().toUpperCase(Locale.ROOT);
    }
}
