package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cModels.C2cPriceAlertTrigger;
import com.surprising.gateway.c2c.model.C2cProfileRows.PriceAlert;
import com.surprising.jdbc.JdbcRows;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只写c2c_price_alerts；基础广告资格由共用只读视图提供。 */
@Repository
public class C2cPriceAlertRepository {
    private final JdbcClient jdbc;

    public C2cPriceAlertRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 预警为分页/锁定根；SKIP LOCKED将当前有界批次交给调用方事务，通知和关闭触发必须共同提交。 */
    public List<C2cPriceAlertTrigger> lockTriggered(int limit) {
        return jdbc.sql(
                        """
                        SELECT p.alert_id AS id, p.user_id, p.market_id, m.asset, m.fiat, p.side, p.target_price
                        FROM c2c_price_alerts p JOIN c2c_markets m ON m.market_id=p.market_id
                        WHERE p.enabled AND EXISTS (
                            SELECT 1 FROM c2c_eligible_ads a WHERE a.market_id=p.market_id AND a.maker_user_id<>p.user_id
                                AND ((p.side='BUY' AND a.side='SELL' AND a.price<=p.target_price)
                                    OR (p.side='SELL' AND a.side='BUY' AND a.price>=p.target_price))
                                AND NOT EXISTS(SELECT 1 FROM c2c_relations r WHERE r.kind='BLOCK' AND
                                    ((r.user_id=p.user_id AND r.target_user_id=a.maker_user_id)
                                        OR (r.target_user_id=p.user_id AND r.user_id=a.maker_user_id)))
                        ) ORDER BY p.created_at, p.alert_id LIMIT ? FOR UPDATE OF p SKIP LOCKED
                        """)
                .params(limit)
                .query(JdbcRows.mapperFor(C2cPriceAlertTrigger.class))
                .list();
    }

    public int fire(List<UUID> ids) {
        if (ids.isEmpty()) return 0;
        return jdbc.sql(
                        "UPDATE c2c_price_alerts SET enabled=false, triggered_at=now(),"
                                + " revision=revision+1 WHERE enabled AND alert_id IN (:ids)")
                .param("ids", ids)
                .update();
    }

    public List<PriceAlert> byUser(long userId) {
        return jdbc.sql(
                        "SELECT *, alert_id AS id FROM c2c_price_alerts WHERE user_id=? ORDER BY"
                                + " created_at DESC, alert_id LIMIT 100")
                .params(userId)
                .query(JdbcRows.mapperFor(PriceAlert.class))
                .list();
    }

    public long enabledCountExcept(long userId, UUID id) {
        return jdbc.sql(
                        "SELECT count(*) FROM c2c_price_alerts WHERE user_id=? AND enabled AND"
                                + " (CAST(? AS uuid) IS NULL OR alert_id<>?)")
                .params(userId, id, id)
                .query(Long.class)
                .single();
    }

    public void insert(
            UUID id, long userId, UUID market, String side, BigDecimal target, boolean enabled) {
        jdbc.sql(
                        "INSERT INTO c2c_price_alerts(alert_id, user_id, market_id, side,"
                                + " target_price, enabled) VALUES(?, ?, ?, ?, ?, ?)")
                .params(id, userId, market, side, target, enabled)
                .update();
    }

    public int replace(
            UUID id,
            long userId,
            long revision,
            UUID market,
            String side,
            BigDecimal target,
            boolean enabled) {
        return jdbc.sql(
                        "UPDATE c2c_price_alerts SET market_id=?, side=?, target_price=?,"
                            + " enabled=?, triggered_at=NULL, revision=revision+1 WHERE alert_id=?"
                            + " AND user_id=? AND revision=?")
                .params(market, side, target, enabled, id, userId, revision)
                .update();
    }

    public void delete(long userId, UUID id) {
        jdbc.sql("DELETE FROM c2c_price_alerts WHERE user_id=? AND alert_id=?")
                .params(userId, id)
                .update();
    }
}
