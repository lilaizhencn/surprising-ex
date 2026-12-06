package com.surprising.gateway.provider.service;

import com.surprising.asset.repository.AssetRepository;
import com.surprising.gateway.provider.auth.service.SensitiveActionVerificationService;
import com.surprising.gateway.provider.client.WithdrawalValuationClient;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.gateway.provider.exception.GatewayExceptions.ProductTransferSecurityException;
import com.surprising.gateway.provider.model.GatewayModels.ProductTransferAmount;
import com.surprising.trading.api.utils.Guards;
import java.math.BigDecimal;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class ProductTransferSecurityService {
    private final GatewayProperties properties;
    private final WithdrawalValuationClient valuationClient;
    private final SensitiveActionVerificationService verificationService;
    private final AssetRepository assets;

    public void requireIfNeeded(
            long userId,
            ProductTransferAmount transfer,
            String emailCode,
            String totpCode,
            Instant now) {
        var asset =
                assets.byAccountingCode(transfer.asset())
                        .orElseThrow(() ->
                                new IllegalArgumentException("transfer asset is not supported"));
        Guards.rejectIf(!asset.listed() || !asset.transferEnabled(), "asset transfer is disabled");
        BigDecimal threshold = properties.getProductTransfer().getVerificationThresholdUsdt();
        if (threshold.signum() > 0) {
            BigDecimal usdtValue;
            try {
                usdtValue =
                        valuationClient.toUsdt(
                                transfer.asset(),
                                BigDecimal.valueOf(transfer.amountUnits())
                                        .divide(BigDecimal.valueOf(asset.scaleUnits())));
            } catch (WithdrawalValuationClient.ValuationUnavailableException ex) {
                throw new ProductTransferSecurityException(
                        ProductTransferSecurityException.Reason.VALUATION_UNAVAILABLE,
                        "transfer valuation is unavailable",
                        ex);
            }
            if (usdtValue.compareTo(threshold) < 0) return;
        }
        if (!verificationService.verify(userId, "LARGE_TRANSFER", emailCode, totpCode, now))
            throw new ProductTransferSecurityException(
                    ProductTransferSecurityException.Reason.VERIFICATION_REQUIRED,
                    "large transfer security verification is required");
    }
}
