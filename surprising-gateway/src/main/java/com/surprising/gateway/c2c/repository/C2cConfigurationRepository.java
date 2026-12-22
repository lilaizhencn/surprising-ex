package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cModels.C2cConfiguration;
import com.surprising.jdbc.JdbcRows;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只访问 c2c_configuration；共享锁随调用方业务事务释放。 */
@Repository
public class C2cConfigurationRepository {
    private final JdbcClient jdbc;

    public C2cConfigurationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public C2cConfiguration get(boolean lock) {
        return jdbc.sql(
                        "SELECT * FROM c2c_configuration WHERE singleton"
                                + (lock ? " FOR SHARE" : ""))
                .query(JdbcRows.mapperFor(C2cConfiguration.class))
                .single();
    }

    public void lockExclusive() {
        jdbc.sql("SELECT singleton FROM c2c_configuration WHERE singleton FOR UPDATE")
                .query()
                .listOfRows();
    }

    public void update(boolean enabled, int maxAds, long actor) {
        jdbc.sql(
                        "UPDATE c2c_configuration SET enabled=?, max_active_ads=?,"
                                + " revision=revision+1, updated_by=?, updated_at=now() WHERE"
                                + " singleton")
                .params(enabled, maxAds, actor)
                .update();
    }
}
