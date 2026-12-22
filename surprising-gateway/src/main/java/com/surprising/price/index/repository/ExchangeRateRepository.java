package com.surprising.price.index.repository;

import com.surprising.jdbc.JdbcRows;
import com.surprising.price.api.model.PriceApiModels.ExchangeRateResponse;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ExchangeRateRepository {
    private static final String SELECT_SQL =
            "SELECT base_currency, quote_currency, rate, provider, rate_time, updated_at FROM"
                    + " price_exchange_rates";
    private static final String UPSERT_SQL =
            """
            INSERT INTO price_exchange_rates (base_currency, quote_currency, rate, provider, rate_time, updated_at)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT (base_currency, quote_currency) DO UPDATE SET
                rate = EXCLUDED.rate, provider = EXCLUDED.provider, rate_time = EXCLUDED.rate_time, updated_at = EXCLUDED.updated_at\
            """;

    private final JdbcClient jdbc;

    public ExchangeRateRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void upsert(
            String baseCurrency,
            String quoteCurrency,
            BigDecimal rate,
            String provider,
            Instant rateTime,
            Instant updatedAt) {
        jdbc.sql(UPSERT_SQL)
                .params(
                        baseCurrency,
                        quoteCurrency,
                        rate,
                        provider,
                        JdbcRows.timestamp(rateTime),
                        JdbcRows.timestamp(updatedAt))
                .update();
    }

    public Optional<ExchangeRateResponse> latest(String baseCurrency, String quoteCurrency) {
        return jdbc.sql(SELECT_SQL + " WHERE base_currency = ? AND quote_currency = ?")
                .params(baseCurrency, quoteCurrency)
                .query(JdbcRows.mapperFor(ExchangeRateResponse.class))
                .optional();
    }

    public List<ExchangeRateResponse> byBaseCurrency(String baseCurrency) {
        return jdbc.sql(SELECT_SQL + " WHERE base_currency = ? ORDER BY quote_currency ASC")
                .params(baseCurrency)
                .query(JdbcRows.mapperFor(ExchangeRateResponse.class))
                .list();
    }

    /** 启动恢复读取当前汇率快照；历史查询仍可单独走仓储。 */
    public List<ExchangeRateResponse> snapshot() {
        return jdbc.sql(SELECT_SQL + " ORDER BY base_currency ASC, quote_currency ASC")
                .query(JdbcRows.mapperFor(ExchangeRateResponse.class))
                .list();
    }
}
