package com.surprising.affiliate.config;

import com.surprising.jpa.JpaSqlOperations;
import org.springframework.stereotype.Component;

/**
 * Same JPA EntityManager/transaction as registration; query timeout applies only to Affiliate SQL.
 */
@Component
public final class AffiliateDatabase {
    private final JpaSqlOperations jpa;

    public AffiliateDatabase(JpaSqlOperations applicationJpa, AffiliateProperties properties) {
        this.jpa = applicationJpa.withQueryTimeout(properties.getQueryTimeoutSeconds());
    }

    public JpaSqlOperations jdbc() {
        return jpa;
    }
}
