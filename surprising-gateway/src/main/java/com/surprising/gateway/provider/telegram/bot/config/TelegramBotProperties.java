package com.surprising.gateway.provider.telegram.bot.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "telegram.bot")
public class TelegramBotProperties {

    private String token = "";
    private String username = "surprising_ex_bot";
    private String webhookUrl = "";
    private String webhookSecret = "";
    private String webappUrl = "https://app.surprising.exchange";
    private boolean pollingEnabled = false;
    private Long alertChatId = null;

    public boolean isConfigured() {
        return token != null && !token.isBlank();
    }
}
