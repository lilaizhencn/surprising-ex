package com.surprising.gateway.provider.service;

import static com.surprising.gateway.provider.service.CustodyWithdrawalPayloadSupport.json;
import static com.surprising.gateway.provider.service.CustodyWithdrawalPayloadSupport.stringValue;

import com.surprising.gateway.provider.client.CustodyWalletClient;
import com.surprising.gateway.provider.model.CustodyWithdrawalModels.WithdrawalRecord;
import com.surprising.gateway.provider.repository.CustodyWithdrawalRepository;
import com.surprising.gateway.provider.support.JsonMappers;
import com.surprising.trading.api.utils.Guards;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import tools.jackson.databind.ObjectMapper;

@Service
@Transactional(propagation = Propagation.NEVER)
public class CustodyWithdrawalReconciliationService {
    private static final Set<String> FAILED_STATUSES = Set.of("FAILED", "REJECTED", "CANCELLED");
    private static final Set<String> SKIP_SUBMIT_STATUSES =
            Set.of("COMPLETED", "REFUNDED", "REJECTED", "FAILED_PENDING");
    private final CustodyWithdrawalStateService states;
    private final CustodyWalletClient walletClient;
    private final CustodyWithdrawalRefundService refundService;
    private final ObjectMapper objectMapper;

    public CustodyWithdrawalReconciliationService(
            CustodyWithdrawalRepository repository,
            CustodyWithdrawalStateService states,
            CustodyWalletClient walletClient,
            CustodyWithdrawalRefundService refundService,
            ObjectMapper objectMapper) {
        this.states = states;
        this.walletClient = walletClient;
        this.refundService = refundService;
        this.objectMapper = JsonMappers.orDefault(objectMapper);
    }

    public void reconcile(WithdrawalRecord record) {
        if (Guards.isBlank(record.externalReference())) return;
        List<Map<String, Object>> matches =
                walletClient.withdrawalsByExternalReference(
                        record.externalReference(), record.chain(), record.assetSymbol(), 2);
        if (matches == null
                || matches.size() != 1
                || !record.externalReference().equals(matches.getFirst().get("externalReference"))
                || !matchesRecord(record, matches.getFirst())) return;
        Map<String, Object> walletRecord = matches.getFirst();
        String walletId =
                stringValue(
                        walletRecord.get("withdrawalId"),
                        stringValue(walletRecord.get("id"), record.walletWithdrawalId()));
        String status = stringValue(walletRecord.get("status"), "").toUpperCase(Locale.ROOT);
        String response = json(objectMapper, walletRecord);
        if ("CONFIRMED".equals(status)) {
            states.markCompleted(record.withdrawalId(), response, walletId);
        } else if (FAILED_STATUSES.contains(status)
                && Boolean.TRUE.equals(walletRecord.get("refundable"))) {
            refundService.refund(
                    record,
                    "custody wallet withdrawal failed",
                    "custody wallet withdrawal failed",
                    json(
                            objectMapper,
                            Map.of("kind", "PRINCIPAL_RELEASED", "receipt", walletRecord)));
        } else if (!SKIP_SUBMIT_STATUSES.contains(record.status())) {
            states.markSubmitted(record.withdrawalId(), response, walletId);
        }
    }

    private boolean matchesRecord(WithdrawalRecord r, Map<String, Object> w) {
        String walletId = stringValue(w.get("withdrawalId"), stringValue(w.get("id"), null));
        String chain = stringValue(w.get("chain"), stringValue(w.get("chainId"), null));
        String asset = stringValue(w.get("assetSymbol"), stringValue(w.get("asset"), null));
        String amount = stringValue(w.get("amount"), stringValue(w.get("withdrawalAmount"), null));
        if (walletId == null
                || (r.walletWithdrawalId() != null && !r.walletWithdrawalId().equals(walletId))
                || !r.toAddress().equals(stringValue(w.get("toAddress"), null))
                || !r.fundingSource().equals(w.get("fundingSource"))
                || !("user:" + r.userId()).equals(stringValue(w.get("subject"), null))
                || chain == null
                || asset == null
                || amount == null
                || !r.chain().equalsIgnoreCase(chain)
                || !r.assetSymbol().equalsIgnoreCase(asset)) return false;
        try {
            return new BigDecimal(amount).compareTo(new BigDecimal(r.fees().receivedAmount())) == 0;
        } catch (NumberFormatException ex) {
            return false;
        }
    }
}
