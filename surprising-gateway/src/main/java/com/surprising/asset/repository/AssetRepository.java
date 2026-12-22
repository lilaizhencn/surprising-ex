package com.surprising.asset.repository;

import com.surprising.asset.model.AssetConfiguration.*;
import com.surprising.jdbc.JdbcRows;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** assets 是币种身份、账务精度和上线状态的唯一来源。 */
@Repository
public class AssetRepository {
    private final JdbcClient jdbc;

    public AssetRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<Asset> list(boolean listedOnly) {
        return jdbc.sql(
                        "SELECT * FROM assets"
                                + (listedOnly ? " WHERE listed AND trading_enabled" : "")
                                + " ORDER BY sort_order ASC, asset_id ASC")
                .query(JdbcRows.mapperFor(Asset.class))
                .list();
    }

    public Map<String, Long> findAll() {
        return list(false).stream()
                .collect(Collectors.toUnmodifiableMap(Asset::asset, Asset::scaleUnits));
    }

    public Optional<Asset> find(int assetId) {
        return jdbc.sql("SELECT * FROM assets WHERE asset_id=?")
                .params(assetId)
                .query(JdbcRows.mapperFor(Asset.class))
                .optional();
    }

    public Optional<Asset> lock(int assetId) {
        return jdbc.sql("SELECT * FROM assets WHERE asset_id=? FOR UPDATE")
                .params(assetId)
                .query(JdbcRows.mapperFor(Asset.class))
                .optional();
    }

    public Optional<Asset> byAccountingCode(String asset) {
        return jdbc.sql("SELECT * FROM assets WHERE asset=?")
                .params(asset)
                .query(JdbcRows.mapperFor(Asset.class))
                .optional();
    }

    public Asset save(AssetRequest v) {
        if (v.assetId() == null) {
            return jdbc.sql(
                            """
                            INSERT INTO assets(asset,display_name,alias_name,asset_type,logo_url,scale_units,
                                display_decimals,sort_order,collateral_haircut_ppm,official_website,explorer_url,
                                listed,visible,trading_enabled,deposit_enabled,withdrawal_enabled,transfer_enabled,
                                internal_transfer_enabled,c2c_enabled,collateral_enabled)
                            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING *\
                            """)
                    .params(
                            v.asset(),
                            v.displayName(),
                            v.aliasName(),
                            v.assetType(),
                            v.logoUrl(),
                            v.scaleUnits(),
                            v.displayDecimals(),
                            v.sortOrder(),
                            v.collateralHaircutPpm(),
                            v.officialWebsite(),
                            v.explorerUrl(),
                            v.listed(),
                            Boolean.TRUE.equals(v.visible()),
                            v.tradingEnabled(),
                            v.depositEnabled(),
                            v.withdrawalEnabled(),
                            v.transferEnabled(),
                            Boolean.TRUE.equals(v.internalTransferEnabled()),
                            Boolean.TRUE.equals(v.c2cEnabled()),
                            Boolean.TRUE.equals(v.collateralEnabled()))
                    .query(JdbcRows.mapperFor(Asset.class))
                    .single();
        }
        return jdbc.sql(
                        """
                        UPDATE assets SET display_name=?,alias_name=?,asset_type=?,logo_url=?,display_decimals=?,
                            sort_order=?,collateral_haircut_ppm=?,official_website=?,explorer_url=?,listed=?,visible=?,
                            trading_enabled=?,deposit_enabled=?,withdrawal_enabled=?,transfer_enabled=?,
                            internal_transfer_enabled=?,c2c_enabled=?,collateral_enabled=?,revision=revision+1,updated_at=now()
                         WHERE asset_id=? RETURNING *\
                        """)
                .params(
                        v.displayName(),
                        v.aliasName(),
                        v.assetType(),
                        v.logoUrl(),
                        v.displayDecimals(),
                        v.sortOrder(),
                        v.collateralHaircutPpm(),
                        v.officialWebsite(),
                        v.explorerUrl(),
                        v.listed(),
                        Boolean.TRUE.equals(v.visible()),
                        v.tradingEnabled(),
                        v.depositEnabled(),
                        v.withdrawalEnabled(),
                        v.transferEnabled(),
                        Boolean.TRUE.equals(v.internalTransferEnabled()),
                        Boolean.TRUE.equals(v.c2cEnabled()),
                        Boolean.TRUE.equals(v.collateralEnabled()),
                        v.assetId())
                .query(JdbcRows.mapperFor(Asset.class))
                .single();
    }
}
