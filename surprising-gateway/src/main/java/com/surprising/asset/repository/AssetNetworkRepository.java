package com.surprising.asset.repository;

import com.surprising.asset.model.AssetConfiguration.*;
import com.surprising.jpa.JpaSqlOperations;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Repository;

@Repository
public class AssetNetworkRepository {
    private final JpaSqlOperations jdbc;

    public AssetNetworkRepository(JpaSqlOperations jdbc) {
        this.jdbc = jdbc;
    }

    public List<Network> enabled() {
        return jdbc.query(
                "SELECT * FROM asset_networks WHERE enabled AND (deposit_enabled OR"
                        + " withdrawal_enabled) ORDER BY is_default DESC, network_id ASC",
                Network.class);
    }

    public List<Network> list(int assetId) {
        return jdbc.query(
                "SELECT * FROM asset_networks WHERE asset_id=? ORDER BY is_default DESC, network_id"
                        + " ASC",
                Network.class,
                assetId);
    }

    public Optional<Network> lock(int assetId, int networkId) {
        return jdbc.queryOptional(
                "SELECT * FROM asset_networks WHERE asset_id=? AND network_id=? FOR UPDATE",
                Network.class,
                assetId,
                networkId);
    }

    public Network save(int assetId, NetworkRequest v) {
        if (Boolean.TRUE.equals(v.isDefault())) {
            jdbc.update(
                    "UPDATE asset_networks SET is_default=FALSE, revision=revision+1,"
                            + " updated_at=now() WHERE asset_id=? AND is_default AND (? IS NULL OR"
                            + " network_id <> ?)",
                    assetId,
                    v.networkId(),
                    v.networkId());
        }
        if (v.networkId() == null) {
            return jdbc.queryForObject(
                    """
                    INSERT INTO asset_networks(
                        asset_id,network_code,display_name,token_standard,contract_address,native_asset,
                        chain_decimals,enabled,is_default,deposit_enabled,withdrawal_enabled,memo_required,
                        internal_withdraw_enabled,auto_withdraw_enabled,maintenance_mode,
                        min_deposit,min_withdrawal,max_withdrawal,daily_max_withdrawal,withdrawal_fee,
                        auto_audit_max_amount,withdraw_precision,confirmations,unlock_confirmations,
                        estimated_arrival_minutes,address_regex,memo_regex,explorer_tx_url_template,special_tips
                    ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING *\
                    """,
                    Network.class,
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
                    v.specialTips());
        }
        return jdbc.queryForObject(
                """
                UPDATE asset_networks SET
                    display_name=?,token_standard=?,enabled=?,is_default=?,deposit_enabled=?,withdrawal_enabled=?,
                    memo_required=?,internal_withdraw_enabled=?,auto_withdraw_enabled=?,maintenance_mode=?,
                    min_deposit=?,min_withdrawal=?,max_withdrawal=?,daily_max_withdrawal=?,withdrawal_fee=?,
                    auto_audit_max_amount=?,withdraw_precision=?,confirmations=?,unlock_confirmations=?,
                    estimated_arrival_minutes=?,address_regex=?,memo_regex=?,explorer_tx_url_template=?,special_tips=?,
                    revision=revision+1,updated_at=now()
                 WHERE asset_id=? AND network_id=? RETURNING *\
                """,
                Network.class,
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
                v.networkId());
    }

    /** 关闭币种充值总开关时级联关闭其所有网络的充值开关。 */
    public int disableDepositByAsset(int assetId) {
        return jdbc.update(
                "UPDATE asset_networks SET deposit_enabled=FALSE, revision=revision+1,"
                        + " updated_at=now() WHERE asset_id=? AND deposit_enabled",
                assetId);
    }

    /** 关闭币种提现总开关时级联关闭其所有网络的提现开关。 */
    public int disableWithdrawalByAsset(int assetId) {
        return jdbc.update(
                "UPDATE asset_networks SET withdrawal_enabled=FALSE, revision=revision+1,"
                        + " updated_at=now() WHERE asset_id=? AND withdrawal_enabled",
                assetId);
    }
}
