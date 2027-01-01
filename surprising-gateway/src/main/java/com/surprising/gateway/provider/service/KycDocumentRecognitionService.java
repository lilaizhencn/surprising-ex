package com.surprising.gateway.provider.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.surprising.trading.api.utils.Guards;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 轻量级 KYC 证件上传自动识别服务：
 * 1) 若配置了 KYC_OCR_API_KEY（支持 OpenAI 兼容 / Gemini 视觉接口），调用视觉模型精准识别证件字段；
 * 2) 未配置外部模型时，内置零依赖解析器自动提取护照 MRZ、PDF 文本流、EXIF/XMP 元数据及文件名中的签发日、有效期、国家与证件类型。
 */
@Service
@Slf4j
public class KycDocumentRecognitionService {
    private static final Pattern RANGE_PATTERN =
            Pattern.compile(
                    "(19\\d{2}|20\\d{2})[./年-](\\d{1,2})[./月-](\\d{1,2})日?\\s*[-~至—]+\\s*(?:(19\\d{2}|20\\d{2})[./年-](\\d{1,2})[./月-](\\d{1,2})日?|(长期|LONG\\s*TERM))",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern DATE_PATTERN =
            Pattern.compile("(19\\d{2}|20\\d{2})[./年-](\\d{1,2})[./月-](\\d{1,2})");
    private static final Pattern MRZ_PASSPORT_PATTERN =
            Pattern.compile("P<[A-Z<]([A-Z]{3})[A-Z<]{20,40}");
    private static final Pattern MRZ_LINE2_EXPIRY =
            Pattern.compile("[A-Z0-9<]{9}[0-9<]([A-Z]{3})(\\d{6})\\d[MFX<](\\d{6})\\d");
    private static final Map<String, String> ISO3_TO_ISO2 =
            Map.ofEntries(
                    Map.entry("CHN", "CN"),
                    Map.entry("USA", "US"),
                    Map.entry("GBR", "GB"),
                    Map.entry("SGP", "SG"),
                    Map.entry("HKG", "HK"),
                    Map.entry("TWN", "TW"),
                    Map.entry("MAC", "MO"),
                    Map.entry("JPN", "JP"),
                    Map.entry("KOR", "KR"),
                    Map.entry("DEU", "DE"),
                    Map.entry("FRA", "FR"),
                    Map.entry("CAN", "CA"),
                    Map.entry("AUS", "AU"),
                    Map.entry("ARE", "AE"),
                    Map.entry("CHE", "CH"),
                    Map.entry("NLD", "NL"),
                    Map.entry("ESP", "ES"),
                    Map.entry("ITA", "IT"),
                    Map.entry("MYS", "MY"),
                    Map.entry("THA", "TH"),
                    Map.entry("VNM", "VN"),
                    Map.entry("IDN", "ID"),
                    Map.entry("IND", "IN"));

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final String ocrApiKey;
    private final String ocrEndpoint;
    private final String ocrModel;

    public KycDocumentRecognitionService(
            ObjectMapper objectMapper,
            @Value("${gateway.kyc.ocr.api-key:${KYC_OCR_API_KEY:}}") String ocrApiKey,
            @Value("${gateway.kyc.ocr.endpoint:${KYC_OCR_ENDPOINT:}}") String ocrEndpoint,
            @Value("${gateway.kyc.ocr.model:${KYC_OCR_MODEL:gpt-4o-mini}}") String ocrModel) {
        this.objectMapper = objectMapper;
        this.ocrApiKey = ocrApiKey == null ? "" : ocrApiKey.trim();
        this.ocrEndpoint = ocrEndpoint == null ? "" : ocrEndpoint.trim();
        this.ocrModel = ocrModel == null ? "gpt-4o-mini" : ocrModel.trim();
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6)).build();
    }

    public record RecognizedDocument(
            String country,
            String documentType,
            String documentIssuedOn,
            String documentExpiresOn,
            String addressIssuedOn,
            String source) {
        public boolean isEmpty() {
            return country == null
                    && documentType == null
                    && documentIssuedOn == null
                    && documentExpiresOn == null
                    && addressIssuedOn == null;
        }
    }

    public RecognizedDocument recognize(
            String slotType, String filename, String contentType, byte[] content) {
        if (content == null || content.length == 0) return null;
        if (Guards.hasText(ocrApiKey)
                && Guards.hasText(ocrEndpoint)
                && contentType != null
                && contentType.startsWith("image/")) {
            RecognizedDocument vision = tryVisionOcr(slotType, contentType, content);
            if (vision != null && !vision.isEmpty()) return vision;
        }
        RecognizedDocument local = extractLocally(slotType, filename, content);
        return local != null && !local.isEmpty() ? local : null;
    }

    private RecognizedDocument tryVisionOcr(String slotType, String contentType, byte[] content) {
        try {
            String dataUrl =
                    "data:" + contentType + ";base64," + Base64.getEncoder().encodeToString(content);
            String prompt =
                    "Extract KYC document metadata from this image (slot="
                            + slotType
                            + "). Return ONLY a JSON object with keys: "
                            + "country (ISO-3166-1 alpha-2 uppercase or null), "
                            + "documentType (ID_CARD|PASSPORT|DRIVING_LICENSE|RESIDENCE_PERMIT or null), "
                            + "documentIssuedOn (YYYY-MM-DD or null), "
                            + "documentExpiresOn (YYYY-MM-DD, use 2099-12-31 for permanent/长期, or null), "
                            + "addressIssuedOn (YYYY-MM-DD or null).";
            Map<String, Object> body =
                    Map.of(
                            "model",
                            ocrModel,
                            "temperature",
                            0,
                            "response_format",
                            Map.of("type", "json_object"),
                            "messages",
                            List.of(
                                    Map.of(
                                            "role",
                                            "user",
                                            "content",
                                            List.of(
                                                    Map.of("type", "text", "text", prompt),
                                                    Map.of(
                                                            "type",
                                                            "image_url",
                                                            "image_url",
                                                            Map.of("url", dataUrl))))));
            HttpRequest request =
                    HttpRequest.newBuilder(URI.create(ocrEndpoint))
                            .timeout(Duration.ofSeconds(12))
                            .header("Authorization", "Bearer " + ocrApiKey)
                            .header("Content-Type", "application/json")
                            .POST(
                                    HttpRequest.BodyPublishers.ofString(
                                            objectMapper.writeValueAsString(body),
                                            StandardCharsets.UTF_8))
                            .build();
            HttpResponse<String> response =
                    httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) return null;
            JsonNode root = objectMapper.readTree(response.body());
            String text = root.path("choices").path(0).path("message").path("content").asText("");
            if (!Guards.hasText(text)) return null;
            JsonNode parsed = objectMapper.readTree(text);
            return new RecognizedDocument(
                    cleanCountry(parsed.path("country").asText(null)),
                    cleanDocType(parsed.path("documentType").asText(null)),
                    cleanDate(parsed.path("documentIssuedOn").asText(null)),
                    cleanDate(parsed.path("documentExpiresOn").asText(null)),
                    cleanDate(parsed.path("addressIssuedOn").asText(null)),
                    "VISION_OCR");
        } catch (Exception ex) {
            log.debug("Vision OCR skipped/failed for slot={}: {}", slotType, ex.getMessage());
            return null;
        }
    }

    private RecognizedDocument extractLocally(String slotType, String filename, byte[] content) {
        String sample =
                (filename == null ? "" : filename + "\n")
                        + extractPrintableText(content, Math.min(content.length, 262_144));
        String upper = sample.toUpperCase(Locale.ROOT);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);

        String country = null;
        String docType = null;
        LocalDate issuedOn = null;
        LocalDate expiresOn = null;
        LocalDate addressIssuedOn = null;

        // 1. Passport MRZ recognition
        Matcher mrz1 = MRZ_PASSPORT_PATTERN.matcher(upper);
        if (mrz1.find()) {
            docType = "PASSPORT";
            country = ISO3_TO_ISO2.get(mrz1.group(1));
        }
        Matcher mrz2 = MRZ_LINE2_EXPIRY.matcher(upper);
        if (mrz2.find()) {
            if (country == null) country = ISO3_TO_ISO2.get(mrz2.group(1));
            LocalDate exp = parseMrzDate(mrz2.group(3), true);
            if (exp != null && !exp.isBefore(today)) expiresOn = exp;
        }

        // 2. Document type & country keywords
        if (docType == null) {
            if (upper.contains("PASSPORT") || sample.contains("护照")) {
                docType = "PASSPORT";
            } else if (upper.contains("DRIVING")
                    || upper.contains("DRIVER")
                    || sample.contains("驾驶证")
                    || sample.contains("驾照")) {
                docType = "DRIVING_LICENSE";
            } else if (upper.contains("RESIDENCE") || sample.contains("居住证")) {
                docType = "RESIDENCE_PERMIT";
            } else if (upper.contains("ID_CARD")
                    || upper.contains("IDCARD")
                    || sample.contains("身份证")
                    || sample.contains("居民身份证")) {
                docType = "ID_CARD";
            }
        }
        if (country == null
                && (sample.contains("中华人民共和国")
                        || sample.contains("居民身份证")
                        || upper.contains("_CN_")
                        || upper.contains("-CN-"))) {
            country = "CN";
        }

        // 3. Date range extraction (e.g. 2016.05.20-2036.05.20 or 2016.05.20-长期)
        Matcher rangeMatcher = RANGE_PATTERN.matcher(sample);
        if (rangeMatcher.find()) {
            LocalDate start =
                    safeDate(rangeMatcher.group(1), rangeMatcher.group(2), rangeMatcher.group(3));
            if (start != null && !start.isAfter(today)) issuedOn = start;
            if (rangeMatcher.group(7) != null) {
                expiresOn = LocalDate.of(2099, 12, 31);
            } else {
                LocalDate end =
                        safeDate(
                                rangeMatcher.group(4),
                                rangeMatcher.group(5),
                                rangeMatcher.group(6));
                if (end != null && !end.isBefore(today)) expiresOn = end;
            }
        }

        // 4. Standalone dates fallback
        if (issuedOn == null || expiresOn == null || "ADDRESS_PROOF".equals(slotType)) {
            Matcher dm = DATE_PATTERN.matcher(sample);
            List<LocalDate> dates = new ArrayList<>();
            while (dm.find() && dates.size() < 12) {
                LocalDate d = safeDate(dm.group(1), dm.group(2), dm.group(3));
                if (d != null && d.getYear() >= 1990 && d.getYear() <= 2099) {
                    dates.add(d);
                }
            }
            if ("ADDRESS_PROOF".equals(slotType)) {
                LocalDate threeMonthsAgo = today.minusMonths(3);
                for (LocalDate d : dates) {
                    if (!d.isBefore(threeMonthsAgo) && !d.isAfter(today)) {
                        addressIssuedOn = d;
                        break;
                    }
                }
            } else {
                for (LocalDate d : dates) {
                    if (expiresOn == null && d.isAfter(today)) {
                        expiresOn = d;
                    } else if (issuedOn == null && !d.isAfter(today) && d.getYear() >= 2000) {
                        issuedOn = d;
                    }
                }
            }
        }

        return new RecognizedDocument(
                country,
                docType,
                issuedOn == null ? null : issuedOn.toString(),
                expiresOn == null ? null : expiresOn.toString(),
                addressIssuedOn == null ? null : addressIssuedOn.toString(),
                "LOCAL_PARSER");
    }

    private static String extractPrintableText(byte[] bytes, int limit) {
        String raw = new String(bytes, 0, limit, StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(Math.min(limit, 4096));
        int run = 0;
        for (int i = 0; i < raw.length() && sb.length() < 16_384; i++) {
            char c = raw.charAt(i);
            if ((c >= 32 && c <= 126) || (c >= 0x4E00 && c <= 0x9FFF) || c == '\n') {
                sb.append(c);
                run++;
            } else if (run > 0) {
                sb.append(' ');
                run = 0;
            }
        }
        return sb.toString();
    }

    private static LocalDate parseMrzDate(String yymmdd, boolean futureBias) {
        if (yymmdd == null || yymmdd.length() != 6) return null;
        try {
            int yy = Integer.parseInt(yymmdd.substring(0, 2));
            int mm = Integer.parseInt(yymmdd.substring(2, 4));
            int dd = Integer.parseInt(yymmdd.substring(4, 6));
            int year = futureBias ? (yy <= 80 ? 2000 + yy : 1900 + yy) : 2000 + yy;
            return LocalDate.of(year, mm, dd);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static LocalDate safeDate(String y, String m, String d) {
        try {
            return LocalDate.of(Integer.parseInt(y), Integer.parseInt(m), Integer.parseInt(d));
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static String cleanCountry(String value) {
        if (!Guards.hasText(value)) return null;
        String v = value.trim().toUpperCase(Locale.ROOT);
        if (v.length() == 3 && ISO3_TO_ISO2.containsKey(v)) return ISO3_TO_ISO2.get(v);
        return v.length() == 2 && v.chars().allMatch(Character::isLetter) ? v : null;
    }

    private static String cleanDocType(String value) {
        if (!Guards.hasText(value)) return null;
        String v = value.trim().toUpperCase(Locale.ROOT);
        return Set.of("ID_CARD", "PASSPORT", "DRIVING_LICENSE", "RESIDENCE_PERMIT").contains(v)
                ? v
                : null;
    }

    private static String cleanDate(String value) {
        if (!Guards.hasText(value)) return null;
        try {
            return LocalDate.parse(value.trim()).toString();
        } catch (RuntimeException ex) {
            return null;
        }
    }
}
