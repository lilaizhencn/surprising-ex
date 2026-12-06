package com.surprising.gateway.provider.repository;

import com.surprising.gateway.provider.model.GatewayModels.GatewayProductSetting;
import com.surprising.jpa.JpaSqlOperations;
import com.surprising.product.api.ProductLine;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Repository;

/** 仅访问 gateway_product_lines；版本比较与更新由同一条 SQL 完成。 */
@Repository
public class GatewayProductLineRepository {
    private static final String COLS =
            "product_line, enabled, version AS configuration_version, updated_by, reason,"
                    + " updated_at";
    private final JpaSqlOperations jdbc;

    public GatewayProductLineRepository(JpaSqlOperations jdbc) {
        this.jdbc = jdbc;
    }

    public List<GatewayProductSetting> list() {
        return jdbc.query(
                "SELECT " + COLS + " FROM gateway_product_lines ORDER BY product_line",
                GatewayProductSetting.class);
    }

    public Optional<GatewayProductSetting> enable(
            ProductLine product, long expectedVersion, String admin, String reason) {
        return jdbc.queryOptional(
                "UPDATE gateway_product_lines SET enabled=true, version=version+1, updated_by=?,"
                    + " reason=?, updated_at=now() WHERE product_line=? AND version=? RETURNING "
                        + COLS,
                GatewayProductSetting.class,
                admin,
                reason,
                product,
                expectedVersion);
    }
}
