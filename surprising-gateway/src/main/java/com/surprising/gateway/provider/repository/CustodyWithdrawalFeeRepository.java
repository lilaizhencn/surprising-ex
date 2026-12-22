package com.surprising.gateway.provider.repository;

import com.surprising.gateway.provider.model.CustodyWithdrawalModels.WithdrawalRecord;
import com.surprising.trading.api.utils.Guards;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** gateway_wallet_withdrawal_fees: immutable platform income recognized once on confirmation. */
@Repository
public class CustodyWithdrawalFeeRepository {
    private final JdbcClient jdbc;

    public CustodyWithdrawalFeeRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void recognize(WithdrawalRecord withdrawal) {
        int inserted =
                jdbc.sql(
                                """
                                INSERT INTO gateway_wallet_withdrawal_fees(withdrawal_id, user_id, asset_symbol, fee_units)
                                VALUES (:withdrawalId, :userId, :assetSymbol, :feeUnits)
                                ON CONFLICT (withdrawal_id) DO NOTHING
                                """)
                        .param("withdrawalId", withdrawal.withdrawalId())
                        .param("userId", withdrawal.userId())
                        .param("assetSymbol", withdrawal.assetSymbol())
                        .param("feeUnits", withdrawal.fees().feeUnits())
                        .update();
        if (inserted == 0) {
            boolean matches =
                    jdbc.sql(
                                    """
                                    SELECT EXISTS(SELECT 1 FROM gateway_wallet_withdrawal_fees
                                    WHERE withdrawal_id = ? AND user_id = ? AND asset_symbol = ? AND fee_units = ?)
                                    """)
                            .params(
                                    withdrawal.withdrawalId(),
                                    withdrawal.userId(),
                                    withdrawal.assetSymbol(),
                                    withdrawal.fees().feeUnits())
                            .query(Boolean.class)
                            .single();
            Guards.rejectStateIf(
                    !matches, "confirmed withdrawal platform fee conflicts with its income entry");
        }
    }
}
