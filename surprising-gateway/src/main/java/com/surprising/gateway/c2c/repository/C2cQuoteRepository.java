package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cModels.*;
import com.surprising.jdbc.JdbcRows;
import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只访问 c2c_quotes；有效时长由业务指定，过期时间仍以数据库时钟计算。 */
@Repository
public class C2cQuoteRepository {
    private final JdbcClient jdbc;

    public C2cQuoteRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 关联订单仅为保留所有已引用报价及审计事实；只删除本表中过期超过一天且未引用的有界批次。 */
    public int deleteExpiredUnreferenced(int limit) {
        return jdbc.sql(
                        """
                        DELETE FROM c2c_quotes WHERE quote_id IN (
                            SELECT q.quote_id FROM c2c_quotes q WHERE q.expires_at<now()-interval '1 day'
                                AND NOT EXISTS(SELECT 1 FROM c2c_orders o WHERE o.quote_id=q.quote_id)
                            ORDER BY q.expires_at LIMIT ? FOR UPDATE OF q SKIP LOCKED)
                        """)
                .params(limit)
                .update();
    }

    public C2cQuote get(UUID id, boolean lock) {
        return jdbc.sql(
                        "SELECT *, quote_id AS id, buyer_fee_units AS fee_units,"
                            + " payment_account_revision AS account_revision FROM c2c_quotes WHERE"
                            + " quote_id=?"
                                + (lock ? " FOR UPDATE" : ""))
                .params(id)
                .query(JdbcRows.mapperFor(C2cQuote.class))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("报价不存在或已过期"));
    }

    public void insert(
            UUID id,
            long userId,
            C2cAd ad,
            C2cMarket market,
            long units,
            long fee,
            BigDecimal fiat,
            C2cPaymentAccount account,
            int validSeconds) {
        jdbc.sql(
                        """
                        INSERT INTO c2c_quotes(quote_id, user_id, ad_id, ad_revision, market_revision, quantity_units, buyer_fee_units,
                            fiat_amount, price, payment_account_id, payment_account_revision, expires_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now()+?*interval '1 second')
                        """)
                .params(
                        id,
                        userId,
                        ad.id(),
                        ad.revision(),
                        market.revision(),
                        units,
                        fee,
                        fiat,
                        ad.price(),
                        account.id(),
                        account.revision(),
                        validSeconds)
                .update();
    }
}
