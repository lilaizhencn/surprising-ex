package com.surprising.gateway.provider.auth.client;

import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.trading.api.utils.Guards;
import java.net.URI;
import java.net.http.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class ResendEmailMessageSender implements EmailMessageSender {
    private final GatewayProperties properties;
    private final com.surprising.gateway.provider.service.GatewayRequestLimits limits;
    private final HttpClient httpClient;

    @Override
    public void send(String recipient, String subject, String text) {
        sendPayload(recipient, subject, null, text);
    }

    @Override
    public void sendHtml(String recipient, String subject, String html, String text) {
        sendPayload(recipient, subject, html, text);
    }

    private void sendPayload(String recipient, String subject, String html, String text) {
        GatewayProperties.Security security = properties.getSecurity();
        Guards.rejectStateIf(
                security.getResendApiKey().isBlank() || security.getResendFrom().isBlank(),
                "resend email provider is not configured");
        limits.checkEmail(recipient);
        StringBuilder payload = new StringBuilder(512);
        payload.append("{\"from\":\"")
                .append(escape(security.getResendFrom()))
                .append("\",\"to\":[\"")
                .append(escape(recipient))
                .append("\"],\"subject\":\"")
                .append(escape(subject))
                .append("\",\"text\":\"")
                .append(escape(text == null ? "" : text))
                .append("\"");
        if (html != null && !html.isBlank()) {
            payload.append(",\"html\":\"").append(escape(html)).append("\"");
        }
        payload.append("}");
        HttpRequest request =
                HttpRequest.newBuilder()
                        .uri(URI.create(security.getResendBaseUrl() + "/emails"))
                        .timeout(java.time.Duration.ofSeconds(10))
                        .header("Authorization", "Bearer " + security.getResendApiKey())
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                        .build();
        try {
            HttpResponse<String> response =
                    httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            Guards.rejectStateIf(
                    response.statusCode() < 200 || response.statusCode() >= 300,
                    () -> "resend email delivery failed: HTTP " + response.statusCode());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("resend email delivery interrupted", ex);
        } catch (java.io.IOException ex) {
            throw new IllegalStateException("resend email delivery failed", ex);
        }
    }

    private String escape(String value) {
        return value.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\r", "\\r")
                .replace("\n", "\\n");
    }
}
