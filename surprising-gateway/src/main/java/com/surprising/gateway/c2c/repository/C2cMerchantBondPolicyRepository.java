package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cModels.C2cBondPolicy;
import com.surprising.jdbc.JdbcRows;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只写c2c_merchant_bond_policy；关联唯一资产只读取权威精度以展示政策金额，不复制资产配置。 */
@Repository
public class C2cMerchantBondPolicyRepository {
    private final JdbcClient jdbc;

    public C2cMerchantBondPolicyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<C2cBondPolicy> find() {
        return jdbc.sql(
                        "SELECT p.asset, p.amount_units, a.scale_units AS asset_scale, p.revision"
                                + " FROM c2c_merchant_bond_policy p JOIN assets a USING(asset)")
                .query(JdbcRows.mapperFor(C2cBondPolicy.class))
                .optional();
    }

    public void save(String asset, long units, long actor) {
        jdbc.sql(
                        """
                        INSERT INTO c2c_merchant_bond_policy(singleton, asset, amount_units, updated_by) VALUES(true, ?, ?, ?)
                        ON CONFLICT(singleton) DO UPDATE SET asset=EXCLUDED.asset, amount_units=EXCLUDED.amount_units,
                            revision=c2c_merchant_bond_policy.revision+1, updated_by=EXCLUDED.updated_by, updated_at=now()
                        """)
                .params(asset, units, actor)
                .update();
    }
}
