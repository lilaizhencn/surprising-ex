package com.surprising.affiliate.config;

import jakarta.validation.constraints.*;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

/** Operational bounds, never an instruction to truncate a member's financial path. */
@Getter
@Setter
@Component
@Validated
@ConfigurationProperties(prefix = "surprising.affiliate")
public class AffiliateProperties {
    @Min(2)
    @Max(16384)
    private int maxPathNodes = 4096;

    @Min(1)
    @Max(256)
    private int feeBatchSize = 64;

    @Min(1)
    @Max(65536)
    private int maxAllocationRows = 8192;

    @Min(25)
    @Max(2000)
    private int batchMillis = 250;

    @Min(1)
    @Max(15)
    private int queryTimeoutSeconds = 2;

    @Min(1)
    @Max(30)
    private int transactionTimeoutSeconds = 5;

    @Min(1)
    @Max(50)
    private int payoutGroups = 16;

    @Min(1)
    @Max(1000)
    private int payoutRows = 256;

    @Min(1)
    @Max(50)
    private int payoutAttempts = 10;

    @Min(30)
    @Max(600)
    private int claimSeconds = 120;

    @Min(1)
    @Max(8)
    private int concurrentReads = 4;

    @Min(1)
    @Max(100000)
    private int maxDeferredFees = 10000;

    @Min(1)
    @Max(64)
    private int deferredBatchSize = 16;

    @Min(1)
    @Max(3600)
    private int deferredRetrySeconds = 60;

    @AssertTrue(message = "allocation row budget must cover one complete path")
    public boolean isCompletePathBudget() {
        return maxAllocationRows >= maxPathNodes;
    }

    @AssertTrue(message = "transaction timeout must cover one query")
    public boolean isValidQueryDeadline() {
        return transactionTimeoutSeconds >= queryTimeoutSeconds;
    }
}
