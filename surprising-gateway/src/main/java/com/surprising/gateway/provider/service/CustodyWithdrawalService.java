package com.surprising.gateway.provider.service;

import static com.surprising.gateway.provider.service.CustodyWithdrawalPayloadSupport.*;

import com.surprising.account.api.model.GatewayAccountModels.BalanceAdjustmentRequest;
import com.surprising.account.provider.exception.AccountCommandRejectedException;
import com.surprising.account.provider.service.AccountCommandGateway;
import com.surprising.asset.service.AssetConfigurationService;
import com.surprising.gateway.provider.client.*;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.gateway.provider.model.CustodyWithdrawalModels;
import com.surprising.gateway.provider.model.CustodyWithdrawalModels.WithdrawalRecord;
import com.surprising.gateway.provider.product.GatewayProductServices;
import com.surprising.gateway.provider.reconciliation.EmergencyWithdrawalCircuitBreaker;
import com.surprising.gateway.provider.repository.CustodyWithdrawalRepository;
import com.surprising.gateway.provider.support.JsonMappers;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
@Slf4j
public class CustodyWithdrawalService {
    private static final Set<String> ADVANCED_OUTCOMES =
            Set.of("SUBMITTED", "COMPLETED", "FAILED_PENDING", "REFUND_PENDING", "REFUNDED");
    private static final Set<String> RECONCILE_STATUSES =
            Set.of("SUBMITTED", "BROADCAST_UNKNOWN", "FAILED_PENDING");
    private static final Set<String> CONTINUE_STATUSES =
            Set.of("PROCESSING", "DEBIT_UNKNOWN", "DEBITED", "BROADCAST_UNKNOWN", "REFUND_PENDING");
    private static final Set<String> ALREADY_DEBITED =
            Set.of("DEBITED", "SUBMITTED", "BROADCAST_UNKNOWN");
    private final GatewayProperties properties;
    private final CustodyWithdrawalRepository repository;
    private final CustodyWithdrawalStateService states;
    private final CustodyWalletClient walletClient;
    private final GatewayProductServices products;
    private final WithdrawalValuationClient valuationClient;
    private final CustodyWithdrawalRefundService refundService;
    private final CustodyWithdrawalReconciliationService reconciliationService;
    private final ObjectMapper objectMapper;
    private final AssetConfigurationService assets;
    private final EmergencyWithdrawalCircuitBreaker circuitBreaker;
    private final CustodyWithdrawalWebhookHandler webhookHandler;

    public CustodyWithdrawalService(
            GatewayProperties properties,
            CustodyWithdrawalRepository repository,
            CustodyWithdrawalStateService states,
            CustodyWalletClient walletClient,
            GatewayProductServices products,
            WithdrawalValuationClient valuationClient,
            CustodyWithdrawalRefundService refundService,
            CustodyWithdrawalReconciliationService reconciliationService,
            ObjectMapper objectMapper,
            AssetConfigurationService assets) {
        this(
                properties,
                repository,
                states,
                walletClient,
                products,
                valuationClient,
                refundService,
                reconciliationService,
                objectMapper,
                assets,
                null,
                null);
    }

    @Autowired
    public CustodyWithdrawalService(
            GatewayProperties properties,
            CustodyWithdrawalRepository repository,
            CustodyWithdrawalStateService states,
            CustodyWalletClient walletClient,
            GatewayProductServices products,
            WithdrawalValuationClient valuationClient,
            CustodyWithdrawalRefundService refundService,
            CustodyWithdrawalReconciliationService reconciliationService,
            ObjectMapper objectMapper,
            AssetConfigurationService assets,
            EmergencyWithdrawalCircuitBreaker circuitBreaker,
            CustodyWithdrawalWebhookHandler webhookHandler) {
        this.properties = properties;
        this.assets = assets;
        this.repository = repository;
        this.states = states;
        this.walletClient = walletClient;
        this.products = products;
        this.valuationClient = valuationClient;
        this.refundService = refundService;
        this.reconciliationService = reconciliationService;
        this.objectMapper = JsonMappers.orDefault(objectMapper);
        this.circuitBreaker = circuitBreaker;
        this.webhookHandler =
                webhookHandler != null
                        ? webhookHandler
                        : new CustodyWithdrawalWebhookHandler(states, this.objectMapper);
    }

    public AssetConfigurationService.WithdrawalQuote quote(
            String asset, String chain, String amount) {
        Guards.rejectIf(
                asset == null || chain == null || amount == null,
                "withdrawal quote fields are required");
        return assets.withdrawalQuote(
                asset.trim().toUpperCase(Locale.ROOT),
                chain.trim().toUpperCase(Locale.ROOT),
                amount.trim());
    }

    public WithdrawalResponse submit(
            long userId, String idempotencyKey, WithdrawalRequest request) {
        Guards.rejectStateIf(
                circuitBreaker != null && !circuitBreaker.isWithdrawalAllowed(),
                () -> "🚨 平台资金风控熔断：提现通道已紧急暂停！原因: " + circuitBreaker.getStopReason());
        validateInput(userId, idempotencyKey, request);
        String normalizedKey = idempotencyKey.trim();
        String requestHash = sha256(canonical(objectMapper, request));
        WithdrawalRecord existing = repository.findByUserAndIdempotency(userId, normalizedKey);
        if (existing != null) {
            requireSameRequest(existing, requestHash);
            return response(existing);
        }
        var quote =
                assets.withdrawalQuote(
                        request.assetSymbol().trim().toUpperCase(Locale.ROOT),
                        request.chain().trim().toUpperCase(Locale.ROOT),
                        request.amount().trim());
        if (request.networkRevision() == null
                || request.networkRevision() != quote.networkRevision())
            throw new IllegalArgumentException(
                    "withdrawal fees or limits changed; request a new quote before confirming");
        var routeOpt = assets.findRoute(quote.asset(), quote.chain());
        BigDecimal amountDec = new BigDecimal(quote.amount());
        BigDecimal usdtValue = valuationClient.toUsdt(quote.asset(), amountDec);
        boolean requiresApproval =
                usdtValue.compareTo(properties.getWithdrawal().getSingleApprovalThresholdUsdt())
                        >= 0;
        BigDecimal dailyLimitUsdt = properties.getWithdrawal().getDailyLimitUsdt();
        if (routeOpt.isPresent()) {
            var route = routeOpt.get();
            validateDestinationAddress(
                    route.addressRegex(), request.toAddress().trim(), quote.chain());
            if (route.memoRequired() && !Guards.hasText(request.memo())) {
                throw new IllegalArgumentException(
                        "memo or destination tag is required for " + quote.chain());
            }
            requiresApproval |=
                    !route.autoWithdrawEnabled()
                            || (route.autoAuditMaxAmount() != null
                                    && amountDec.compareTo(route.autoAuditMaxAmount()) >= 0);
            if (route.dailyMaxWithdrawal() != null && route.dailyMaxWithdrawal().signum() > 0) {
                BigDecimal netDaily =
                        valuationClient.toUsdt(quote.asset(), route.dailyMaxWithdrawal());
                if (netDaily != null && netDaily.signum() > 0)
                    dailyLimitUsdt = dailyLimitUsdt.min(netDaily);
            }
        }
        String externalRef =
                "custody-wallet-withdrawal:"
                        + sha256(userId + ":" + normalizedKey).substring(0, 32);
        var normalized =
                new WithdrawalRequest(
                        null,
                        quote.chain(),
                        quote.asset(),
                        request.toAddress().trim(),
                        quote.amount(),
                        request.externalReference(),
                        request.networkRevision(),
                        Guards.hasText(request.memo()) ? request.memo().trim() : null);
        WithdrawalRecord record =
                states.createOrGet(
                                new CustodyWithdrawalModels.CreateRequest(
                                        userId,
                                        normalizedKey,
                                        requestHash,
                                        quote.chain(),
                                        quote.asset(),
                                        null,
                                        normalized.toAddress(),
                                        quote.amount(),
                                        quote.amountUnits(),
                                        usdtValue,
                                        externalRef,
                                        externalRef,
                                        payload(objectMapper, normalized, externalRef),
                                        requiresApproval,
                                        dailyLimitUsdt,
                                        new CustodyWithdrawalModels.FeeSnapshot(
                                                quote.fee(),
                                                quote.feeUnits(),
                                                quote.receivedAmount(),
                                                quote.receivedUnits(),
                                                quote.networkId(),
                                                quote.networkRevision()),
                                        "TENANT_POOL"))
                        .record();
        return ("PENDING_APPROVAL".equals(record.status()) || terminal(record.status()))
                ? response(record)
                : continueSubmission(record);
    }

    private static void validateDestinationAddress(String regex, String address, String chain) {
        if (regex.isBlank()) return;
        try {
            Guards.rejectIf(
                    !Pattern.compile(regex).matcher(address).matches(),
                    () -> "invalid withdrawal destination address format for " + chain);
        } catch (PatternSyntaxException ex) {
            throw new IllegalStateException(
                    "invalid addressRegex configured for withdrawal chain " + chain, ex);
        }
    }

    public WithdrawalResponse replay(long userId, String key, WithdrawalRequest request) {
        validateInput(userId, key, request);
        var existing = repository.findByUserAndIdempotency(userId, key.trim());
        if (existing == null) return null;
        requireSameRequest(existing, sha256(canonical(objectMapper, request)));
        return response(existing);
    }

    private void requireSameRequest(WithdrawalRecord existing, String hash) {
        Guards.rejectIf(
                !existing.requestHash().equals(hash),
                "idempotency key was reused with a different withdrawal request");
    }

    public WithdrawalResponse submission(long userId, String reference) {
        if (userId <= 0 || reference == null || !reference.matches("[A-Za-z0-9._:-]{8,128}"))
            throw new IllegalArgumentException("withdrawal reference is invalid");
        var record = repository.findByUserAndIdempotency(userId, reference);
        return record == null ? null : response(record);
    }

    public WithdrawalResponse approve(
            UUID withdrawalId, long adminUserId, String adminUsername, String reason) {
        return continueSubmission(states.approve(withdrawalId, adminUserId, adminUsername, reason));
    }

    public WithdrawalResponse reject(
            UUID withdrawalId, long adminUserId, String adminUsername, String reason) {
        return response(states.reject(withdrawalId, adminUserId, adminUsername, reason));
    }

    public WithdrawalResponse retry(
            UUID withdrawalId, long adminUserId, String adminUsername, String reason) {
        return continueSubmission(
                states.recordAdminRetry(withdrawalId, adminUserId, adminUsername, reason));
    }

    public List<Map<String, Object>> adminList(String status, int limit) {
        return repository.list(status, limit).stream()
                .map(CustodyWithdrawalService::adminRow)
                .toList();
    }

    private static Map<String, Object> adminRow(WithdrawalRecord r) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("withdrawalId", r.withdrawalId());
        row.put("userId", r.userId());
        row.put("idempotencyKey", r.idempotencyKey());
        row.put("chain", r.chain());
        row.put("assetSymbol", r.assetSymbol());
        row.put("custodyAddressId", r.custodyAddressId());
        row.put("fundingSource", r.fundingSource());
        row.put("subject", "user:" + r.userId());
        row.put("toAddress", r.toAddress());
        row.put("amount", r.amount());
        row.put("amountUnits", r.amountUnits());
        row.put("fee", r.fees().fee());
        row.put("receivedAmount", r.fees().receivedAmount());
        row.put("networkRevision", r.fees().networkRevision());
        row.put("usdtValue", r.usdtValue());
        row.put("externalReference", r.externalReference());
        row.put("status", r.status());
        row.put("walletResponse", r.walletResponse());
        row.put("walletWithdrawalId", r.walletWithdrawalId());
        row.put("errorCode", r.errorCode());
        row.put("errorMessage", r.errorMessage());
        row.put("createdAt", r.createdAt());
        row.put("updatedAt", r.updatedAt());
        row.put("submittedAt", r.submittedAt());
        row.put("completedAt", r.completedAt());
        row.put("adminUserId", r.adminUserId());
        row.put("adminUsername", r.adminUsername());
        row.put("adminReason", r.adminReason());
        return row;
    }

    public List<Map<String, Object>> history(long userId, String chain, String asset, int limit) {
        List<Map<String, Object>> rows = new ArrayList<>();
        boolean custodyUnavailable = false;
        try {
            walletClient
                    .withdrawals(userId, chain, asset, limit)
                    .forEach(item -> rows.add(new LinkedHashMap<>(item)));
        } catch (IllegalStateException ex) {
            custodyUnavailable = true;
        }
        for (WithdrawalRecord r : repository.listForUser(userId, chain, asset, limit)) {
            Map<String, Object> matched =
                    rows.stream()
                            .filter(row -> matchesHistoryRow(r, row))
                            .findFirst()
                            .orElseGet(() -> {
                                Map<String, Object> created = new LinkedHashMap<>();
                                rows.add(created);
                                return created;
                            });
            matched.put(
                    "id",
                    r.walletWithdrawalId() == null
                            ? r.withdrawalId().toString()
                            : r.walletWithdrawalId());
            matched.put("gatewayWithdrawalId", r.withdrawalId().toString());
            matched.put("status", r.status());
            matched.put("chain", r.chain());
            matched.put("asset", r.assetSymbol());
            matched.put("amount", r.amount());
            matched.put("platformFee", r.fees().fee());
            matched.put("receivedAmount", r.fees().receivedAmount());
            matched.put("toAddress", r.toAddress());
            matched.put("externalReference", r.externalReference());
            matched.put("usdtValue", r.usdtValue());
            matched.put("errorMessage", r.errorMessage());
            matched.put("custodyWalletUnavailable", custodyUnavailable);
            matched.put("createdAt", r.createdAt());
            matched.put("updatedAt", r.updatedAt());
        }
        rows.sort(
                Comparator.comparing((Map<String, Object> row) -> historyTime(row.get("createdAt")))
                        .reversed());
        return rows.stream().limit(Math.max(1, Math.min(limit, 200))).toList();
    }

    private static boolean matchesHistoryRow(WithdrawalRecord r, Map<String, Object> row) {
        String walletId = stringValue(row.get("withdrawalId"), stringValue(row.get("id"), null));
        return (r.walletWithdrawalId() != null && r.walletWithdrawalId().equals(walletId))
                || (r.externalReference().equals(row.get("externalReference"))
                        && matchesPayload(r, row));
    }

    private static Instant historyTime(Object value) {
        if (value instanceof Instant instant) return instant;
        try {
            return Instant.parse(String.valueOf(value));
        } catch (DateTimeParseException ex) {
            return Instant.MIN;
        }
    }

    public void reconcileFailedWithdrawals() {
        var claimed =
                repository.claimRecoverable(
                        properties.getWithdrawal().getFailureReconciliationDelay(),
                        properties.getCustodyWallet().getRequestTimeout().plusSeconds(30),
                        50);
        for (WithdrawalRecord record : claimed) {
            try {
                if (RECONCILE_STATUSES.contains(record.status()))
                    reconciliationService.reconcile(record);
                var current = repository.find(record.withdrawalId());
                if (current != null && CONTINUE_STATUSES.contains(current.status()))
                    continueSubmission(current);
            } catch (RuntimeException ex) {
                log.warn(
                        "custody withdrawal failure reconciliation remains pending: {}",
                        record.withdrawalId(),
                        ex);
            }
        }
    }

    private WithdrawalResponse continueSubmission(WithdrawalRecord record) {
        Guards.rejectStateIf(record == null, "withdrawal intent does not exist");
        if ("REFUND_PENDING".equals(record.status())) {
            refund(
                    record,
                    "custody wallet withdrawal refund retry",
                    "custody wallet withdrawal refund retry",
                    null);
            return response(repository.find(record.withdrawalId()));
        }
        if (terminal(record.status()) || "FAILED_PENDING".equals(record.status()))
            return response(record);
        if (!ALREADY_DEBITED.contains(record.status())) {
            debit(record);
            record = states.markDebited(record.withdrawalId(), "custody wallet withdrawal");
        }
        if ("SUBMITTED".equals(record.status())) return response(record);
        UUID withdrawalId = record.withdrawalId();
        Map<String, Object> walletResponse;
        try {
            walletResponse =
                    walletClient.createWithdrawal(
                            record.userId(),
                            withdrawalPayload(record),
                            custodyIdempotencyKey(record));
        } catch (CustodyWalletClient.CustodyWalletRejectedException ex) {
            if (!ex.matches(custodyIdempotencyKey(record), withdrawalPayload(record))) {
                states.markBroadcastUnknown(
                        withdrawalId, "{}", "custody refusal has no matching permanent receipt");
                throw new WithdrawalUnknownException("custody refusal identity is unverified", ex);
            }
            refund(
                    record,
                    "custody wallet withdrawal rejected refund",
                    "custody wallet rejected withdrawal",
                    rejectionEvidence(objectMapper, ex));
            throw new WithdrawalRejectedException(
                    "custody wallet rejected withdrawal; funds were released", ex);
        } catch (RuntimeException ex) {
            WithdrawalResponse advanced =
                    markUnknownOrRecover(
                            withdrawalId,
                            () -> states.markBroadcastUnknown(withdrawalId, "{}", message(ex)));
            if (advanced != null) return advanced;
            throw new WithdrawalUnknownException("custody wallet withdrawal status is unknown", ex);
        }
        String walletWithdrawalId =
                walletResponse == null
                        ? null
                        : stringValue(
                                walletResponse.get("withdrawalId"),
                                stringValue(walletResponse.get("id"), null));
        String walletExtRef =
                walletResponse == null
                        ? null
                        : stringValue(
                                walletResponse.get("externalReference"),
                                stringValue(walletResponse.get("external_reference"), null));
        if (walletWithdrawalId == null
                || !record.externalReference().equals(walletExtRef)
                || !matchesPayload(record, walletResponse)) {
            WithdrawalResponse advanced =
                    markUnknownOrRecover(
                            withdrawalId,
                            () ->
                                    states.markBroadcastUnknown(
                                            withdrawalId,
                                            json(objectMapper, walletResponse),
                                            "custody wallet response identity does not match local"
                                                    + " withdrawal",
                                            null));
            if (advanced != null) return advanced;
            throw new WithdrawalUnknownException(
                    "custody wallet withdrawal identity is unknown", null);
        }
        try {
            return response(
                    states.markSubmitted(
                            record.withdrawalId(),
                            json(objectMapper, walletResponse),
                            walletWithdrawalId));
        } catch (IllegalStateException ex) {
            WithdrawalResponse advanced = recoverAdvanced(record.withdrawalId());
            if (advanced != null) return advanced;
            throw ex;
        }
    }

    private WithdrawalResponse markUnknownOrRecover(UUID withdrawalId, Runnable stateUpdate) {
        try {
            stateUpdate.run();
            return null;
        } catch (IllegalStateException stateEx) {
            WithdrawalResponse advanced = recoverAdvanced(withdrawalId);
            if (advanced != null) return advanced;
            throw stateEx;
        }
    }

    private WithdrawalResponse recoverAdvanced(UUID withdrawalId) {
        WithdrawalRecord current = repository.find(withdrawalId);
        return current != null && ADVANCED_OUTCOMES.contains(current.status())
                ? response(current)
                : null;
    }

    @Transactional
    public void handleWebhook(String eventType, Map<String, Object> event) {
        webhookHandler.handleWebhook(eventType, event);
    }

    @Transactional
    public void handleWebhook(String providerEventId, String eventType, Map<String, Object> event) {
        webhookHandler.handleWebhook(providerEventId, eventType, event);
    }

    private void debit(WithdrawalRecord record) {
        try {
            adjustSpotBalance(
                    products,
                    record.userId(),
                    record.assetSymbol(),
                    -record.amountUnits(),
                    record.spotDebitReference(),
                    "custody wallet withdrawal");
        } catch (AccountCommandRejectedException ex) {
            if ("IDEMPOTENCY_CONFLICT".equals(ex.errorCode())) {
                states.markDebitUnknown(
                        record.withdrawalId(),
                        "spot adjustment reference conflicts with an existing command");
                throw new WithdrawalUnknownException("spot adjustment outcome is unverified", ex);
            }
            states.markRejected(record.withdrawalId(), "SPOT_REJECTED", message(ex));
            throw new WithdrawalRejectedException("spot account rejected withdrawal", ex);
        } catch (RuntimeException ex) {
            states.markDebitUnknown(record.withdrawalId(), message(ex));
            throw new WithdrawalUnknownException("spot account debit status is unknown", ex);
        }
    }

    static void adjustSpotBalance(
            GatewayProductServices products,
            long userId,
            String asset,
            long amountUnits,
            String referenceId,
            String reason) {
        Guards.rejectIf(
                userId <= 0L || Guards.isBlank(asset) || Guards.isBlank(referenceId),
                "spot balance adjustment request is invalid");
        products.service(ProductLine.SPOT, AccountCommandGateway.class)
                .adjustBalance(
                        new BalanceAdjustmentRequest(
                                userId,
                                asset.trim().toUpperCase(Locale.ROOT),
                                amountUnits,
                                referenceId,
                                Objects.requireNonNullElse(reason, "")),
                        null,
                        null);
    }

    private void refund(
            WithdrawalRecord record, String spotReason, String stateReason, String walletResponse) {
        try {
            refundService.refund(record, spotReason, stateReason, walletResponse);
        } catch (RuntimeException ex) {
            states.markRefundPending(record.withdrawalId(), message(ex));
            throw new WithdrawalUnknownException("withdrawal refund status is unknown", ex);
        }
    }

    public record WithdrawalRequest(
            UUID custodyAddressId,
            String chain,
            String assetSymbol,
            String toAddress,
            String amount,
            String externalReference,
            Long networkRevision,
            String memo) {
        public WithdrawalRequest(
                UUID custodyAddressId,
                String chain,
                String assetSymbol,
                String toAddress,
                String amount,
                String externalReference,
                Long networkRevision) {
            this(
                    custodyAddressId,
                    chain,
                    assetSymbol,
                    toAddress,
                    amount,
                    externalReference,
                    networkRevision,
                    null);
        }
    }

    public record WithdrawalResponse(
            UUID withdrawalId,
            String status,
            String walletWithdrawalId,
            BigDecimal usdtValue,
            Instant createdAt,
            Instant updatedAt,
            String amount,
            String fee,
            String receivedAmount,
            long networkRevision) {}

    public static class WithdrawalRejectedException extends IllegalStateException {
        public WithdrawalRejectedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static class WithdrawalUnknownException extends IllegalStateException {
        public WithdrawalUnknownException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
