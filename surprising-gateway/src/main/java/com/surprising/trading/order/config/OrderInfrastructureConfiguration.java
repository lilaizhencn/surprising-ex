package com.surprising.trading.order.config;

import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import org.springframework.boot.context.properties.bind.*;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
public class OrderInfrastructureConfiguration {
    @Bean
    public TradingOrderProperties tradingOrderProperties(Environment env) {
        var p = new TradingOrderProperties();
        var binder = Binder.get(env);
        binder.bind("surprising.trading.order.product-line", ProductLine.class)
                .ifBound(p::setProductLine);
        binder.bind("surprising.trading.order.aeron", Bindable.ofInstance(p.getAeron()));
        Guards.requireNonNull(p.getProductLine(), "order product line required");
        return p;
    }
}
