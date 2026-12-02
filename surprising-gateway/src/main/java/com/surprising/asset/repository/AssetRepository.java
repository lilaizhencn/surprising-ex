package com.surprising.asset.repository;

import com.surprising.asset.model.AssetConfiguration.Asset;
import com.surprising.asset.model.AssetConfiguration.AssetRequest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import com.surprising.jpa.JpaSqlOperations;
import org.springframework.stereotype.Repository;

/** assets 是币种身份、账务精度和上线状态的唯一来源。 */
@Repository
public class AssetRepository {
    private final JpaSqlOperations jdbc;

    public AssetRepository(JpaSqlOperations jdbc) { this.jdbc = jdbc; }

    public List<Asset> list(boolean listedOnly) {
        return jdbc.query("SELECT * FROM assets" + (listedOnly ? " WHERE listed AND trading_enabled" : "")
                + " ORDER BY sort_order ASC, asset_id ASC", this::map);
    }

    public java.util.Map<String, Long> findAll() {
        return list(false).stream().collect(java.util.stream.Collectors.toUnmodifiableMap(Asset::asset, Asset::scaleUnits));
    }

    public Optional<Asset> find(int assetId) {
        return jdbc.query("SELECT * FROM assets WHERE asset_id=?", this::map, assetId).stream().findFirst();
    }

    public Optional<Asset> lock(int assetId) {
        return jdbc.query("SELECT * FROM assets WHERE asset_id=? FOR UPDATE", this::map, assetId).stream().findFirst();
    }

    public Optional<Asset> byAccountingCode(String asset) {
        return jdbc.query("SELECT * FROM assets WHERE asset=?", this::map, asset).stream().findFirst();
    }

    public Asset save(AssetRequest value) {
        if (value.assetId() == null) {
            return jdbc.queryForObject("""
                    INSERT INTO assets(asset,display_name,alias_name,asset_type,logo_url,scale_units,
                        display_decimals,sort_order,collateral_haircut_ppm,official_website,explorer_url,
                        listed,visible,trading_enabled,deposit_enabled,withdrawal_enabled,transfer_enabled,
                        internal_transfer_enabled,c2c_enabled,collateral_enabled)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING *
                    """, this::map,
                    value.asset(), value.displayName(), value.aliasName(), value.assetType(), value.logoUrl(),
                    value.scaleUnits(), value.displayDecimals(), value.sortOrder(), value.collateralHaircutPpm(),
                    value.officialWebsite(), value.explorerUrl(), value.listed(),
                    Boolean.TRUE.equals(value.visible()), value.tradingEnabled(), value.depositEnabled(),
                    value.withdrawalEnabled(), value.transferEnabled(),
                    Boolean.TRUE.equals(value.internalTransferEnabled()),
                    Boolean.TRUE.equals(value.c2cEnabled()),
                    Boolean.TRUE.equals(value.collateralEnabled()));
        }
        return jdbc.queryForObject("""
                UPDATE assets SET display_name=?,alias_name=?,asset_type=?,logo_url=?,display_decimals=?,
                    sort_order=?,collateral_haircut_ppm=?,official_website=?,explorer_url=?,
                    listed=?,visible=?,trading_enabled=?,deposit_enabled=?,withdrawal_enabled=?,
                    transfer_enabled=?,internal_transfer_enabled=?,c2c_enabled=?,collateral_enabled=?,
                    revision=revision+1,updated_at=now() WHERE asset_id=? RETURNING *
                """, this::map,
                value.displayName(), value.aliasName(), value.assetType(), value.logoUrl(),
                value.displayDecimals(), value.sortOrder(), value.collateralHaircutPpm(),
                value.officialWebsite(), value.explorerUrl(), value.listed(),
                Boolean.TRUE.equals(value.visible()), value.tradingEnabled(), value.depositEnabled(),
                value.withdrawalEnabled(), value.transferEnabled(),
                Boolean.TRUE.equals(value.internalTransferEnabled()),
                Boolean.TRUE.equals(value.c2cEnabled()),
                Boolean.TRUE.equals(value.collateralEnabled()),
                value.assetId());
    }

    private Asset map(ResultSet rs, int row) throws SQLException {
        return new Asset(
                rs.getInt("asset_id"),
                rs.getString("asset"),
                rs.getString("display_name"),
                rs.getString("alias_name"),
                rs.getString("asset_type"),
                rs.getString("logo_url"),
                rs.getLong("scale_units"),
                rs.getInt("display_decimals"),
                rs.getInt("sort_order"),
                rs.getLong("collateral_haircut_ppm"),
                rs.getString("official_website"),
                rs.getString("explorer_url"),
                rs.getBoolean("listed"),
                rs.getBoolean("visible"),
                rs.getBoolean("trading_enabled"),
                rs.getBoolean("deposit_enabled"),
                rs.getBoolean("withdrawal_enabled"),
                rs.getBoolean("transfer_enabled"),
                rs.getBoolean("internal_transfer_enabled"),
                rs.getBoolean("c2c_enabled"),
                rs.getBoolean("collateral_enabled"),
                rs.getLong("revision"),
                rs.getTimestamp("updated_at").toInstant());
    }
}
