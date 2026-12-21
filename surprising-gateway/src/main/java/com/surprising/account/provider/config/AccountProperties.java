package com.surprising.account.provider.config;

import com.surprising.gateway.provider.config.AeronConnectionProperties;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@ConfigurationProperties(prefix = "surprising.account")
public class AccountProperties {
    /** 必须由部署配置显式指定，禁止缺省落到永续产品线。 */
    @Setter private ProductLine productLine;

    private Aeron aeron = new Aeron();

    public void setAeron(Aeron aeron) {
        this.aeron = aeron == null ? new Aeron() : aeron;
    }

    @Getter
    public static class Aeron extends AeronConnectionProperties {
        private String sourceIdentity = "account-provider-node";

        public void setSourceIdentity(String sourceIdentity) {
            Guards.requireNonBlank(sourceIdentity, "账户 Aeron sourceIdentity 不能为空");
            this.sourceIdentity = sourceIdentity.trim();
        }

        private int clientConnections = 4;

        public void setClientConnections(int clientConnections) {
            Guards.rejectIf(
                    clientConnections < 1 || clientConnections > 64,
                    "aeron client connections must be in [1,64]");
            this.clientConnections = clientConnections;
        }
    }
}
