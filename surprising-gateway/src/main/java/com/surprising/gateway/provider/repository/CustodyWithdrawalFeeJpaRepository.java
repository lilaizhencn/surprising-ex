package com.surprising.gateway.provider.repository;

import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface CustodyWithdrawalFeeJpaRepository
        extends JpaRepository<CustodyWithdrawalFeeEntity, UUID> {
    @Modifying
    @Transactional
    @Query(
            value =
                    """
                    INSERT INTO gateway_wallet_withdrawal_fees(withdrawal_id, user_id, asset_symbol, fee_units)
                    VALUES (:withdrawalId, :userId, :assetSymbol, :feeUnits)
                    ON CONFLICT (withdrawal_id) DO NOTHING
                    """,
            nativeQuery = true)
    int insertIfAbsent(
            @Param("withdrawalId") UUID withdrawalId,
            @Param("userId") long userId,
            @Param("assetSymbol") String assetSymbol,
            @Param("feeUnits") long feeUnits);
}
