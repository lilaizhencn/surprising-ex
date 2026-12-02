package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cConfiguration;
import com.surprising.jpa.JpaSqlOperations;
import org.springframework.stereotype.Repository;

/** 只访问 c2c_configuration；共享锁随调用方业务事务释放。 */
@Repository
public class C2cConfigurationRepository {
    private final JpaSqlOperations jdbc;

    public C2cConfigurationRepository(JpaSqlOperations jdbc) { this.jdbc = jdbc; }

    public C2cConfiguration get(boolean lock) {
        return jdbc.queryForObject("SELECT * FROM c2c_configuration WHERE singleton" + (lock ? " FOR SHARE" : ""),
                (row, n) -> new C2cConfiguration(row.getBoolean("enabled"), row.getLong("escrow_user_id"),
                        row.getLong("fee_user_id"), row.getInt("max_active_ads"), row.getLong("revision")));
    }
    public void lockExclusive() {
        jdbc.queryForList("SELECT singleton FROM c2c_configuration WHERE singleton FOR UPDATE");
    }
    public void update(boolean enabled,int maxAds,long actor) {
        jdbc.update("UPDATE c2c_configuration SET enabled=?,max_active_ads=?,revision=revision+1,updated_by=?,updated_at=now() WHERE singleton",
                enabled,maxAds,actor);
    }

}
