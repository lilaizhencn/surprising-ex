package com.surprising.gateway.provider.service;

import static com.surprising.gateway.provider.service.CustodyWithdrawalPayloadSupport.json;
import static com.surprising.gateway.provider.service.CustodyWithdrawalPayloadSupport.stringValue;

import com.surprising.gateway.provider.model.CustodyWithdrawalModels.WithdrawalRecord;
import com.surprising.gateway.provider.support.JsonMappers;
import com.surprising.trading.api.utils.Guards;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
public class CustodyWithdrawalWebhookHandler {
    private static final Set<String> TERMINAL_STATUSES =
            Set.of("COMPLETED", "REFUNDED", "REJECTED");
    private final CustodyWithdrawalStateService states;
    private final ObjectMapper objectMapper;

    @Autowired
    public CustodyWithdrawalWebhookHandler(
            CustodyWithdrawalStateService states, ObjectMapper objectMapper) {
        this.states = states;
        this.objectMapper = JsonMappers.orDefault(objectMapper);
    }

    @Transactional
    public void handleWebhook(String eventType, Map<String, Object> event) {
        handleWebhook(null, eventType, event);
    }

    @Transactional
    public void handleWebhook(String providerEventId, String eventType, Map<String, Object> event) {
        if (!(event.get("data") instanceof Map<?, ?> raw))
            throw new IllegalArgumentException("withdrawal webhook data is invalid");
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) raw;
        String walletId = stringValue(data.get("withdrawalId"), null);
        String extRef = stringValue(data.get("externalReference"), null);
        Guards.rejectIf(
                walletId == null || extRef == null,
                "withdrawal webhook wallet id and external reference are required");
        WithdrawalRecord record =
                providerEventId == null
                        ? states.findByWalletReference(walletId, extRef)
                        : states.findByWalletReference(walletId, extRef, providerEventId);
        Guards.requireNonNull(record, "withdrawal webhook does not match a local withdrawal");
        String type = eventType.toUpperCase(Locale.ROOT);
        validateWebhookData(record, data);
        String response = json(objectMapper, event);
        if (TERMINAL_STATUSES.contains(record.status())) {
            boolean idempotent =
                    ("COMPLETED".equals(record.status()) && "WITHDRAWAL.CONFIRMED".equals(type))
                            || ("REFUNDED".equals(record.status())
                                    && "WITHDRAWAL.FAILED".equals(type));
            Guards.rejectStateIf(
                    !idempotent, "withdrawal webhook conflicts with terminal local status");
            String msg = "idempotent terminal webhook: " + type;
            if (providerEventId == null)
                states.recordWebhookObservation(record.withdrawalId(), walletId, response, msg);
            else
                states.recordWebhookObservation(
                        record.withdrawalId(), walletId, response, msg, providerEventId);
            return;
        }
        switch (type) {
            case "WITHDRAWAL.CREATED", "WITHDRAWAL.BROADCAST" -> {
                if (providerEventId == null)
                    states.markSubmitted(record.withdrawalId(), response, walletId);
                else
                    states.markSubmitted(
                            record.withdrawalId(), response, walletId, providerEventId);
            }
            case "WITHDRAWAL.BROADCAST_UNKNOWN" -> {
                if (!states.recordLateBroadcastUnknownObservation(
                        record.withdrawalId(),
                        walletId,
                        response,
                        "late broadcast-unknown webhook ignored after local status advanced",
                        providerEventId)) {
                    if (providerEventId == null)
                        states.markBroadcastUnknown(
                                record.withdrawalId(),
                                response,
                                "custody wallet broadcast status is unknown",
                                walletId);
                    else
                        states.markBroadcastUnknown(
                                record.withdrawalId(),
                                response,
                                "custody wallet broadcast status is unknown",
                                walletId,
                                providerEventId);
                }
            }
            case "WITHDRAWAL.CONFIRMED" -> {
                if (providerEventId == null)
                    states.markCompleted(record.withdrawalId(), response, walletId);
                else
                    states.markCompleted(
                            record.withdrawalId(), response, walletId, providerEventId);
            }
            case "WITHDRAWAL.FAILED" -> {
                if (providerEventId == null)
                    states.markFailurePending(
                            record.withdrawalId(),
                            response,
                            "custody wallet withdrawal failed",
                            walletId);
                else
                    states.markFailurePending(
                            record.withdrawalId(),
                            response,
                            "custody wallet withdrawal failed",
                            walletId,
                            providerEventId);
            }
            default ->
                    throw new IllegalArgumentException("unsupported withdrawal webhook event type");
        }
    }

    private void validateWebhookData(WithdrawalRecord record, Map<String, Object> data) {
        Guards.rejectIf(
                !record.fundingSource().equals(data.get("fundingSource"))
                        || !("user:" + record.userId()).equals(data.get("subject")),
                "withdrawal webhook funding source or beneficiary does not match local intent");
        Guards.rejectIf(
                !record.toAddress().equals(data.get("toAddress")),
                "withdrawal webhook recipient does not match local intent");
        String asset = stringValue(data.get("assetSymbol"), stringValue(data.get("asset"), null));
        Guards.rejectIf(
                asset == null || !record.assetSymbol().equalsIgnoreCase(asset),
                "withdrawal webhook asset does not match local intent");
        String chain = stringValue(data.get("chain"), stringValue(data.get("chainId"), null));
        Guards.rejectIf(
                chain == null || !record.chain().equalsIgnoreCase(chain),
                "withdrawal webhook chain does not match local intent");
        String amount =
                stringValue(data.get("amount"), stringValue(data.get("withdrawalAmount"), null));
        Guards.requireNonNull(amount, "withdrawal webhook amount does not match local intent");
        try {
            Guards.rejectIf(
                    new BigDecimal(amount).compareTo(new BigDecimal(record.fees().receivedAmount()))
                            != 0,
                    "withdrawal webhook amount does not match local intent");
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("withdrawal webhook amount is invalid", ex);
        }
    }
}
