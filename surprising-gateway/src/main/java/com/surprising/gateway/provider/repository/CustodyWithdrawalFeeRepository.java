package com.surprising.gateway.provider.repository;

import com.surprising.gateway.provider.model.CustodyWithdrawalModels.WithdrawalRecord;
import com.surprising.trading.api.utils.Guards;
import org.springframework.stereotype.Repository;

/** gateway_wallet_withdrawal_fees: immutable platform income recognized once on confirmation. */
@Repository
public class CustodyWithdrawalFeeRepository {
    private final CustodyWithdrawalFeeJpaRepository jpa;

    public CustodyWithdrawalFeeRepository(CustodyWithdrawalFeeJpaRepository jpa) {
        this.jpa = jpa;
    }

    public void recognize(WithdrawalRecord withdrawal) {
        int inserted =
                jpa.insertIfAbsent(
                        withdrawal.withdrawalId(),
                        withdrawal.userId(),
                        withdrawal.assetSymbol(),
                        withdrawal.fees().feeUnits());
        if (inserted == 0) {
            boolean matches =
                    jpa.findById(withdrawal.withdrawalId())
                            .map(existing ->
                                    existing.getUserId() == withdrawal.userId()
                                            && withdrawal
                                                    .assetSymbol()
                                                    .equals(existing.getAssetSymbol())
                                            && existing.getFeeUnits()
                                                    == withdrawal.fees().feeUnits())
                            .orElse(false);
            Guards.rejectStateIf(
                    !matches, "confirmed withdrawal platform fee conflicts with its income entry");
        }
    }
}
