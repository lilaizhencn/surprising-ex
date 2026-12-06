package com.surprising.gateway.provider.config;

import static com.surprising.gateway.provider.config.ConfigValues.*;

import com.surprising.trading.api.utils.Guards;
import java.time.Duration;
import java.util.*;
import lombok.Getter;
import lombok.Setter;

public final class GatewayKycProperties {
    private GatewayKycProperties() {}

    @Getter
    public static class KycDocuments {
        @Setter private boolean enabled;
        private String type = "s3";
        private String endpoint = "";
        private String bucket = "";
        private String region = "us-east-1";
        private String accessKey = "";
        private String secretKey = "";
        private String rootPath = "/tmp/surprising-kyc-documents";
        private String prefix = "kyc";
        private long maxFileSizeBytes = 15L * 1024L * 1024L;

        public void setType(String v) {
            type = nonBlankTrim(v, "s3").toLowerCase(Locale.ROOT);
        }

        public void setEndpoint(String v) {
            endpoint = stripTrailingSlashes(nonNull(v).trim());
        }

        public void setBucket(String v) {
            bucket = nonNull(v).trim();
        }

        public void setRegion(String v) {
            region = nonBlankTrim(v, "us-east-1");
        }

        public void setAccessKey(String v) {
            accessKey = nonNull(v).trim();
        }

        public void setSecretKey(String v) {
            secretKey = nonNull(v);
        }

        public void setRootPath(String v) {
            rootPath = nonBlank(v, "/tmp/surprising-kyc-documents");
        }

        public void setPrefix(String v) {
            prefix = stripSlashes(nonBlankTrim(v, "kyc"));
        }

        public void setMaxFileSizeBytes(long v) {
            maxFileSizeBytes = v <= 0 ? 15L * 1024L * 1024L : v;
        }
    }

    @Getter
    public static class Kyc {
        private String provider = "SUMSUB";
        private Duration validity = Duration.ofDays(365);
        @Setter private boolean simulationEnabled = true;
        private Sumsub sumsub = new Sumsub();
        private Veriff veriff = new Veriff();

        public void setValidity(Duration v) {
            Guards.rejectIf(
                    v == null
                            || v.isNegative()
                            || v.isZero()
                            || v.compareTo(Duration.ofDays(3650)) > 0,
                    "KYC validity must be positive and at most ten years");
            validity = v;
        }

        public void setProvider(String v) {
            provider = nonBlankTrim(v, "SUMSUB").toUpperCase(Locale.ROOT);
        }

        public void setSumsub(Sumsub v) {
            sumsub = orNew(v, Sumsub::new);
        }

        public void setVeriff(Veriff v) {
            veriff = orNew(v, Veriff::new);
        }
    }

    @Getter
    public static class Sumsub {
        @Setter private String appToken = "";
        @Setter private String secretKey = "";
        @Setter private String webhookSecret = "";
        private Map<String, String> levelNames =
                new LinkedHashMap<>(Map.of("INDIVIDUAL_BASIC", "basic-kyc-level"));
        private String baseUrl = "https://api.sumsub.com";

        public void setLevelNames(Map<String, String> values) {
            levelNames = new LinkedHashMap<>();
            if (values == null) return;
            values.forEach((k, v) -> {
                String name = k.trim().toUpperCase(Locale.ROOT).replace('-', '_');
                Guards.rejectIf(
                        !name.matches("(INDIVIDUAL|BUSINESS)_(BASIC|STANDARD|ENHANCED)"),
                        "unsupported Sumsub verification option");
                String flow = nonNull(v).trim();
                Guards.rejectIf(
                        !flow.isEmpty() && levelNames.containsValue(flow),
                        "each KYC option requires a distinct Sumsub flow");
                levelNames.put(name, flow);
            });
        }

        public String levelName(String applicantType, String kycLevel) {
            String value = levelNames.get(applicantType + "_" + kycLevel);
            Guards.requireNonBlank(value, "the requested KYC verification flow is not configured");
            return value;
        }

        public void setBaseUrl(String v) {
            baseUrl = stripTrailingSlashes(nonBlankTrim(v, "https://api.sumsub.com"));
        }
    }

    @Getter
    public static class Veriff {
        private String kycLevel = "BASIC";
        @Setter private String apiKey = "";
        @Setter private String sharedSecret = "";
        private String baseUrl = "https://stationapi.veriff.com";
        @Setter private String callbackUrl = "";

        public void setKycLevel(String v) {
            String n = nonNull(v).trim().toUpperCase(Locale.ROOT);
            Guards.rejectIf(
                    !List.of("BASIC", "STANDARD", "ENHANCED").contains(n),
                    "unsupported Veriff verification level");
            kycLevel = n;
        }

        public void setBaseUrl(String v) {
            baseUrl = stripTrailingSlashes(nonBlankTrim(v, "https://stationapi.veriff.com"));
        }
    }
}
