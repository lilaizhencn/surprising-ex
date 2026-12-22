package com.surprising.gateway.provider.auth.repository;

import com.surprising.jdbc.JdbcRows;
import java.time.Instant;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只访问gateway_kyc_provider_events；Service事务同时提交回执去重、资料结果与通知意图。 */
@Repository
public class KycProviderEventRepository {
    private final JdbcClient jdbc;

    public KycProviderEventRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean record(String provider, String eventKey, Instant now) {
        return jdbc.sql(
                                "INSERT INTO gateway_kyc_provider_events(provider, event_key,"
                                        + " received_at) VALUES (?, ?, ?) ON CONFLICT(provider,"
                                        + " event_key) DO NOTHING")
                        .params(provider, eventKey, JdbcRows.timestamp(now))
                        .update()
                == 1;
    }
}
