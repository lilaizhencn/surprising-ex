package com.surprising.price.mark.config;

import com.surprising.gateway.provider.config.AeronConnectionProperties;
import com.surprising.price.common.*;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.Duration;
import lombok.Getter;
import lombok.Setter;
import org.springframework.validation.annotation.Validated;

@Getter
@Validated
public class MarkPriceProperties {
    private ProductLine productLine = ProductLine.LINEAR_PERPETUAL;
    @Setter private volatile Calculation calculation = new Calculation();

    @Setter
    private volatile PriceCoordinationProperties coordination = new PriceCoordinationProperties();

    @Setter private PriceAuditProperties audit = new PriceAuditProperties();
    private Aeron aeron = new Aeron();

    public void setAeron(Aeron aeron) {
        this.aeron = aeron == null ? new Aeron() : aeron;
    }

    public void setProductLine(ProductLine productLine) {
        this.productLine = productLine == null ? ProductLine.LINEAR_PERPETUAL : productLine;
    }

    @Getter
    public static class Aeron extends AeronConnectionProperties {
        private int clientConnections = 1;

        public void setClientConnections(int clientConnections) {
            Guards.rejectIf(clientConnections != 1, "price Aeron requires one client connection");
            this.clientConnections = clientConnections;
        }
    }

    public boolean isFundingRateExpected() {
        return productLine.isFundingProduct();
    }

    @Getter
    @Setter
    public static class Calculation {
        @Min(100)
        @Max(1000)
        private long publishIntervalMs = 1000L;

        private Duration basisWindow = Duration.ofSeconds(60);
        private Duration maxInputAge = Duration.ofSeconds(5);
        private BigDecimal clampRatio = new BigDecimal("0.03");
        private int defaultFundingIntervalHours = 8;
        private int scale = 18;
    }
}
