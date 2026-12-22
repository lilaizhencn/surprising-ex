package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cModels.C2cMarket;
import com.surprising.jdbc.JdbcRows;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 负责 c2c_markets。关联 assets 仅为读取权威 scale_units 和币种交易开关，避免复制资产精度。 */
@Repository
public class C2cMarketRepository {
    private static final String SELECT =
            "SELECT m.*, m.market_id AS id, a.scale_units AS asset_scale FROM c2c_markets m JOIN"
                    + " assets a USING(asset)";
    private final JdbcClient jdbc;

    public C2cMarketRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<C2cMarket> list(boolean activeOnly) {
        return jdbc.sql(
                        SELECT
                                + " WHERE (NOT ? OR (m.enabled AND a.listed AND a.trading_enabled))"
                                + " ORDER BY m.fiat, m.asset")
                .params(activeOnly)
                .query(JdbcRows.mapperFor(C2cMarket.class))
                .list();
    }

    public Optional<C2cMarket> find(UUID id, boolean activeOnly) {
        return jdbc.sql(
                        SELECT
                                + " WHERE m.market_id=? AND (NOT ? OR (m.enabled AND a.listed AND"
                                + " a.trading_enabled))")
                .params(id, activeOnly)
                .query(JdbcRows.mapperFor(C2cMarket.class))
                .optional();
    }

    public Map<UUID, C2cMarket> byIds(Set<UUID> ids) {
        if (ids.isEmpty()) return Map.of();
        return jdbc
                .sql(SELECT + " WHERE m.market_id IN (:ids)")
                .param("ids", ids)
                .query(JdbcRows.mapperFor(C2cMarket.class))
                .list()
                .stream()
                .collect(Collectors.toMap(C2cMarket::id, Function.identity()));
    }

    public void insert(C2cMarket market) {
        jdbc.sql(
                        """
                        INSERT INTO c2c_markets(market_id, asset, fiat, fiat_decimals, enabled, min_fiat, max_fiat, min_price, max_price,
                            buyer_fee_ppm, payment_window_seconds, max_open_orders, require_kyc, vip_min_completed)
                        VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)
                .params(
                        market.id(),
                        market.asset(),
                        market.fiat(),
                        market.fiatDecimals(),
                        market.enabled(),
                        market.minFiat(),
                        market.maxFiat(),
                        market.minPrice(),
                        market.maxPrice(),
                        market.buyerFeePpm(),
                        market.paymentWindowSeconds(),
                        market.maxOpenOrders(),
                        market.requireKyc(),
                        market.vipMinCompleted())
                .update();
    }

    public void update(C2cMarket market) {
        jdbc.sql(
                        """
                        UPDATE c2c_markets SET enabled=?, min_fiat=?, max_fiat=?, min_price=?, max_price=?, buyer_fee_ppm=?, payment_window_seconds=?,
                            max_open_orders=?, require_kyc=?, vip_min_completed=?, revision=revision+1, updated_at=now() WHERE market_id=?
                        """)
                .params(
                        market.enabled(),
                        market.minFiat(),
                        market.maxFiat(),
                        market.minPrice(),
                        market.maxPrice(),
                        market.buyerFeePpm(),
                        market.paymentWindowSeconds(),
                        market.maxOpenOrders(),
                        market.requireKyc(),
                        market.vipMinCompleted(),
                        market.id())
                .update();
    }
}
