package com.surprising.gateway.provider.service;

import com.surprising.gateway.provider.client.CustodyWalletClient;
import com.surprising.gateway.provider.model.CustodyWithdrawalModels;
import com.surprising.gateway.provider.model.CustodyWithdrawalModels.WithdrawalRecord;
import com.surprising.gateway.provider.service.CustodyWithdrawalService.*;
import com.surprising.gateway.provider.support.Sha256Digests;
import com.surprising.trading.api.utils.Guards;
import java.math.BigDecimal;
import java.util.*;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

final class CustodyWithdrawalPayloadSupport {
    private static final Set<String> TERMINAL_STATUSES =
            Set.of("SUBMITTED", "COMPLETED", "REFUNDED", "REJECTED");

    private CustodyWithdrawalPayloadSupport() {}

    static String rejectionEvidence(
            ObjectMapper mapper, CustodyWalletClient.CustodyWalletRejectedException ex) {
        return json(
                mapper,
                Map.of(
                        "kind",
                        "SUBMISSION_REFUSAL",
                        "receipt",
                        mapper.readValue(ex.responseBody(), Map.class)));
    }

    static Map<String, Object> withdrawalPayload(WithdrawalRecord record) {
        return CustodyWithdrawalModels.custodyRequest(record);
    }

    static String payload(ObjectMapper mapper, WithdrawalRequest r, String externalReference) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("custodyAddressId", r.custodyAddressId());
        p.put("chain", r.chain());
        p.put("assetSymbol", r.assetSymbol());
        p.put("toAddress", r.toAddress());
        if (Guards.hasText(r.memo())) p.put("memo", r.memo().trim());
        p.put("amount", r.amount());
        p.put("externalReference", externalReference);
        if (Guards.hasText(r.externalReference()))
            p.put("clientExternalReference", r.externalReference().trim());
        p.put("confirmed", true);
        return json(mapper, p);
    }

    static String canonical(ObjectMapper mapper, WithdrawalRequest r) {
        return json(
                mapper,
                List.of(
                        r.chain().trim().toUpperCase(Locale.ROOT),
                        r.assetSymbol().trim().toUpperCase(Locale.ROOT),
                        r.toAddress().trim(),
                        new BigDecimal(r.amount().trim()).stripTrailingZeros().toPlainString(),
                        r.externalReference() == null ? "" : r.externalReference().trim(),
                        r.custodyAddressId() == null ? "" : r.custodyAddressId().toString(),
                        r.networkRevision() == null ? "" : r.networkRevision().toString()));
    }

    static String json(ObjectMapper mapper, Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JacksonException ex) {
            throw new IllegalStateException("withdrawal payload cannot be serialized", ex);
        }
    }

    static String stringValue(Object value, String fallback) {
        return value == null || String.valueOf(value).isBlank() ? fallback : String.valueOf(value);
    }

    static boolean matchesPayload(WithdrawalRecord r, Map<String, Object> p) {
        if (p == null) return false;
        try {
            return r.fundingSource().equals(p.get("fundingSource"))
                    && ("user:" + r.userId()).equals(p.get("subject"))
                    && r.chain().equalsIgnoreCase(String.valueOf(p.get("chain")))
                    && r.assetSymbol()
                            .equalsIgnoreCase(
                                    stringValue(
                                            p.get("assetSymbol"), stringValue(p.get("asset"), "")))
                    && r.toAddress().equals(p.get("toAddress"))
                    && new BigDecimal(String.valueOf(p.get("amount")))
                                    .compareTo(new BigDecimal(r.fees().receivedAmount()))
                            == 0;
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    static boolean terminal(String status) {
        return TERMINAL_STATUSES.contains(status);
    }

    static void validateInput(long userId, String key, WithdrawalRequest r) {
        if (userId <= 0L
                || key == null
                || !key.matches("[A-Za-z0-9._:-]{8,128}")
                || r == null
                || r.custodyAddressId() != null
                || invalidText(r.chain(), 32)
                || invalidText(r.assetSymbol(), 32)
                || invalidText(r.toAddress(), 160)
                || invalidText(r.amount(), 120)
                || (r.externalReference() != null && r.externalReference().length() > 160))
            throw new IllegalArgumentException("withdrawal request is invalid");
    }

    private static boolean invalidText(String v, int maxLen) {
        return Guards.isBlank(v) || v.length() > maxLen;
    }

    static String sha256(String value) {
        return Sha256Digests.hex(value);
    }

    static String message(Throwable t) {
        return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
    }

    static String custodyIdempotencyKey(WithdrawalRecord r) {
        return Guards.hasText(r.externalReference())
                ? r.externalReference()
                : "custody-wallet-idempotency:" + sha256(r.userId() + ":" + r.idempotencyKey());
    }

    static WithdrawalResponse response(WithdrawalRecord r) {
        return new WithdrawalResponse(
                r.withdrawalId(),
                r.status(),
                r.walletWithdrawalId(),
                r.usdtValue(),
                r.createdAt(),
                r.updatedAt(),
                r.amount(),
                r.fees().fee(),
                r.fees().receivedAmount(),
                r.fees().networkRevision());
    }
}
