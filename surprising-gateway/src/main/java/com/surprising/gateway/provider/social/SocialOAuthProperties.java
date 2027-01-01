package com.surprising.gateway.provider.social;

import com.surprising.trading.api.utils.Guards;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** 轻量级第三方 OAuth2 配置（X / Instagram 配置 client-id & client-secret 即自动激活）。 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "surprising.social")
public class SocialOAuthProperties {
    private String frontendBaseUrl = "https://ex.surprising.cc";
    private OAuthProviderConfig x = new OAuthProviderConfig(
            "https://twitter.com/i/oauth2/authorize",
            "https://api.twitter.com/2/oauth2/token",
            "https://api.twitter.com/2/users/me?user.fields=profile_image_url,username,name",
            "users.read tweet.read");
    private OAuthProviderConfig instagram = new OAuthProviderConfig(
            "https://www.instagram.com/oauth/authorize",
            "https://api.instagram.com/oauth/access_token",
            "https://graph.instagram.com/me?fields=id,username,name,profile_picture_url",
            "instagram_business_basic");

    @Getter
    @Setter
    public static class OAuthProviderConfig {
        private String clientId = "";
        private String clientSecret = "";
        private String redirectUri = "";
        private String authorizeUrl;
        private String tokenUrl;
        private String userInfoUrl;
        private String scopes;

        public OAuthProviderConfig() {}

        public OAuthProviderConfig(
                String authorizeUrl, String tokenUrl, String userInfoUrl, String scopes) {
            this.authorizeUrl = authorizeUrl;
            this.tokenUrl = tokenUrl;
            this.userInfoUrl = userInfoUrl;
            this.scopes = scopes;
        }

        public boolean isConfigured() {
            return Guards.hasText(clientId)
                    && Guards.hasText(clientSecret)
                    && Guards.hasText(redirectUri);
        }
    }
}
