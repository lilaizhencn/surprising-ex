package com.surprising.realtime.provider.export.repository;

import com.surprising.jpa.JpaSqlOperations;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;

/** 必要关联读取例外：合并策略表market_maker_strategies及设置表market_maker_business_settings中的做市账号。 */
@Repository
@ConditionalOnProperty(
        prefix = "surprising.trade-export",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class MarketMakerProjectionAccountsRepository {
    private final JpaSqlOperations jdbc;
    private final Set<Long> configuredMakerAccounts;

    public MarketMakerProjectionAccountsRepository(JpaSqlOperations jdbc) {
        this(jdbc, "");
    }

    @Autowired
    public MarketMakerProjectionAccountsRepository(
            JpaSqlOperations jdbc,
            @Value("${surprising.trade-export.internal-maker-accounts:}")
                    String configuredAccounts) {
        this.jdbc = jdbc;
        this.configuredMakerAccounts =
                Guards.isBlank(configuredAccounts)
                        ? Set.of()
                        : Arrays.stream(configuredAccounts.split(","))
                                .map(String::trim)
                                .filter(s -> !s.isEmpty())
                                .map(Long::parseLong)
                                .collect(Collectors.toUnmodifiableSet());
    }

    public Set<Long> marketMakerAccounts(ProductLine product) {
        Set<Long> accounts =
                new HashSet<>(
                        jdbc.queryForList(
                                """
                                SELECT unnest(account_ids) FROM market_maker_strategies WHERE product_line=?
                                UNION SELECT value::bigint FROM market_maker_business_settings,
                                    jsonb_array_elements_text(settings->'trade'->'accountIds') WHERE product_line=?\
                                """,
                                Long.class,
                                product,
                                product));
        accounts.addAll(configuredMakerAccounts);
        return accounts;
    }
}
