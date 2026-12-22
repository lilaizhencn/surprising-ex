package com.surprising.asset.repository;

import com.surprising.asset.model.AssetConfiguration.*;
import com.surprising.jdbc.JdbcRows;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AssetNetworkRepository {
    private final JdbcClient jdbc;

    public AssetNetworkRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<Network> enabled() {
        return jdbc.sql(
                        "SELECT * FROM asset_networks WHERE enabled AND (deposit_enabled OR"
                                + " withdrawal_enabled) ORDER BY is_default DESC, network_id ASC")
                .query(JdbcRows.mapperFor(Network.class))
                .list();
    }

    public List<Network> list(int assetId) {
        return jdbc.sql(
                        "SELECT * FROM asset_networks WHERE asset_id=? ORDER BY is_default DESC,"
                                + " network_id ASC")
                .params(assetId)
                .query(JdbcRows.mapperFor(Network.class))
                .list();
    }

    public Optional<Network> lock(int assetId, int networkId) {
        return jdbc.sql("SELECT * FROM asset_networks WHERE asset_id=? AND network_id=? FOR UPDATE")
                .params(assetId, networkId)
                .query(JdbcRows.mapperFor(Network.class))
                .optional();
    }

    public Network save(int assetId, NetworkRequest v) {
        if (Boolean.TRUE.equals(v.isDefault())) {
            jdbc.sql(
                            "UPDATE asset_networks SET is_default=FALSE, revision=revision+1,"
                                + " updated_at=now() WHERE asset_id=? AND is_default AND (? IS NULL"
                                + " OR network_id <> ?)")
                    .params(assetId, v.networkId(), v.networkId())
                    .update();
        }
        if (v.networkId() == null) {
            return jdbc.sql(
                            """
                            INSERT INTO asset_networks(
                                asset_id,network_code,display_name,token_standard,contract_address,native_asset,
                                chain_decimals,enabled,is_default,deposit_enabled,withdrawal_enabled,memo_required,
                                internal_withdraw_enabled,auto_withdraw_enabled,maintenance_mode,
                                min_deposit,min_withdrawal,max_withdrawal,daily_max_withdrawal,withdrawal_fee,
                                auto_audit_max_amount,withdraw_precision,confirmations,unlock_confirmations,
                                estimated_arrival_minutes,address_regex,memo_regex,explorer_tx_url_template,special_tips
                            ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING *\
                            """)
                    .params(
                            assetId,
                            v.networkCode(),
                            v.displayName(),
                            v.tokenStandard(),
                            v.contractAddress(),
                            v.nativeAsset(),
                            v.chainDecimals(),
                            Boolean.TRUE.equals(v.enabled()),
                            Boolean.TRUE.equals(v.isDefault()),
                            v.depositEnabled(),
                            v.withdrawalEnabled(),
                            Boolean.TRUE.equals(v.memoRequired()),
                            Boolean.TRUE.equals(v.internalWithdrawEnabled()),
                            Boolean.TRUE.equals(v.autoWithdrawEnabled()),
                            Boolean.TRUE.equals(v.maintenanceMode()),
                            v.minDeposit(),
                            v.minWithdrawal(),
                            v.maxWithdrawal(),
                            v.dailyMaxWithdrawal(),
                            v.withdrawalFee(),
                            v.autoAuditMaxAmount(),
                            v.withdrawPrecision(),
                            v.confirmations(),
                            v.unlockConfirmations(),
                            v.estimatedArrivalMinutes(),
                            v.addressRegex(),
                            v.memoRegex(),
                            v.explorerTxUrlTemplate(),
                            v.specialTips())
                    .query(JdbcRows.mapperFor(Network.class))
                    .single();
        }
        return jdbc.sql(
                        """
                        UPDATE asset_networks SET
                            display_name=?,token_standard=?,enabled=?,is_default=?,deposit_enabled=?,withdrawal_enabled=?,
                            memo_required=?,internal_withdraw_enabled=?,auto_withdraw_enabled=?,maintenance_mode=?,
                            min_deposit=?,min_withdrawal=?,max_withdrawal=?,daily_max_withdrawal=?,withdrawal_fee=?,
                            auto_audit_max_amount=?,withdraw_precision=?,confirmations=?,unlock_confirmations=?,
                            estimated_arrival_minutes=?,address_regex=?,memo_regex=?,explorer_tx_url_template=?,special_tips=?,
                            revision=revision+1,updated_at=now()
                         WHERE asset_id=? AND network_id=? RETURNING *\
                        """)
                .params(
                        v.displayName(),
                        v.tokenStandard(),
                        Boolean.TRUE.equals(v.enabled()),
                        Boolean.TRUE.equals(v.isDefault()),
                        v.depositEnabled(),
                        v.withdrawalEnabled(),
                        Boolean.TRUE.equals(v.memoRequired()),
                        Boolean.TRUE.equals(v.internalWithdrawEnabled()),
                        Boolean.TRUE.equals(v.autoWithdrawEnabled()),
                        Boolean.TRUE.equals(v.maintenanceMode()),
                        v.minDeposit(),
                        v.minWithdrawal(),
                        v.maxWithdrawal(),
                        v.dailyMaxWithdrawal(),
                        v.withdrawalFee(),
                        v.autoAuditMaxAmount(),
                        v.withdrawPrecision(),
                        v.confirmations(),
                        v.unlockConfirmations(),
                        v.estimatedArrivalMinutes(),
                        v.addressRegex(),
                        v.memoRegex(),
                        v.explorerTxUrlTemplate(),
                        v.specialTips(),
                        assetId,
                        v.networkId())
                .query(JdbcRows.mapperFor(Network.class))
                .single();
    }

    /** 关闭币种充值总开关时级联关闭其所有网络的充值开关。 */
    public int disableDepositByAsset(int assetId) {
        return jdbc.sql(
                        "UPDATE asset_networks SET deposit_enabled=FALSE, revision=revision+1,"
                                + " updated_at=now() WHERE asset_id=? AND deposit_enabled")
                .params(assetId)
                .update();
    }

    /** 关闭币种提现总开关时级联关闭其所有网络的提现开关。 */
    public int disableWithdrawalByAsset(int assetId) {
        return jdbc.sql(
                        "UPDATE asset_networks SET withdrawal_enabled=FALSE, revision=revision+1,"
                                + " updated_at=now() WHERE asset_id=? AND withdrawal_enabled")
                .params(assetId)
                .update();
    }
}
