package com.surprising.gateway.provider.repository;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.UUID;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "gateway_wallet_withdrawal_fees")
@Getter
@Setter
@NoArgsConstructor
public class CustodyWithdrawalFeeEntity {
    @Id
    @Column(name = "withdrawal_id")
    private UUID withdrawalId;
    @Column(name = "user_id")
    private long userId;
    @Column(name = "asset_symbol")
    private String assetSymbol;
    @Column(name = "fee_units")
    private long feeUnits;
}
