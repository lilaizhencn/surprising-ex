package com.surprising.price.common;

import java.time.Duration;
import lombok.Getter;
import lombok.Setter;

/** 指数价与标记价共用的协调租约配置。 */
@Getter
@Setter public class PriceCoordinationProperties {
    private boolean enabled = true;
    private String nodeId;
    private Duration leaseDuration = Duration.ofSeconds(15);
}
