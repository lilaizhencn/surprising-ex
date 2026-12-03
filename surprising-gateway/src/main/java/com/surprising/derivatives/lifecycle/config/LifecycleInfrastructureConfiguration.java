package com.surprising.derivatives.lifecycle.config;

import com.surprising.adl.provider.config.AdlProperties;
import com.surprising.insurance.provider.config.InsuranceProperties;
import com.surprising.liquidation.provider.config.LiquidationProperties;
import com.surprising.risk.provider.config.RiskProperties;
import com.surprising.trading.api.utils.Guards;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** Only deployment connections bind from the environment; business settings load from PostgreSQL. */
@Configuration(proxyBeanMethods = false)
public class LifecycleInfrastructureConfiguration {
    @Bean
    public LiquidationProperties liquidationProperties(RiskProperties risk) {
        var properties = new LiquidationProperties();
        properties.setProductLine(risk.getProductLine());
        return properties;
    }

    @Bean
    public InsuranceProperties insuranceProperties(Environment environment, RiskProperties risk) {
        var properties = new InsuranceProperties();
        properties.setProductLine(risk.getProductLine());
        Binder.get(environment).bind("surprising.insurance", Bindable.ofInstance(properties));
        Guards.rejectStateIf(properties.getProductLine() != risk.getProductLine(), "insurance and lifecycle must use the same product line");
        return properties;
    }

    @Bean
    public AdlProperties adlProperties(RiskProperties risk) {
        var properties = new AdlProperties();
        properties.setProductLine(risk.getProductLine());
        return properties;
    }
}
