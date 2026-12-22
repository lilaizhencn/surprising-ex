package com.surprising.affiliate.repository;

import com.surprising.affiliate.config.AffiliateDatabase;
import com.surprising.affiliate.model.AffiliateModels.*;
import com.surprising.jdbc.JdbcRows;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Reads only the generic, committed financial projection, using a bounded product cursor. */
@Repository
public class AffiliateFeeSourceRepository {
    private final JdbcClient jdbc;

    public AffiliateFeeSourceRepository(AffiliateDatabase database) {
        this.jdbc = database.jdbc();
    }

    public List<Fee> read(String product, SourceCursor after, int limit) {
        return jdbc.sql(
                        """
                        SELECT cluster_position,product_line,user_id,order_id,asset,fee_units,occurred_at FROM trade_fee_facts
                        WHERE product_line=? AND (cluster_position,order_id)>(?,?) AND fee_units>0 ORDER BY cluster_position,order_id LIMIT ?\
                        """)
                .params(product, after.clusterPosition(), after.orderId(), limit)
                .query(JdbcRows.mapperFor(Fee.class))
                .list();
    }
}
