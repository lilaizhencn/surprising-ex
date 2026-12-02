package com.surprising.price.common;

import java.time.Duration;
import lombok.Getter;
import lombok.Setter;

/** 指数价与标记价共用的审计保留配置。 */
@Getter
@Setter
public class PriceAuditProperties {
    private Duration retention = Duration.ofDays(3);
    private long cleanupDelayMs = Duration.ofMinutes(1).toMillis();
    private int cleanupBatchSize = 10_000;
    private int maxBatchesPerRun = 10;
}
