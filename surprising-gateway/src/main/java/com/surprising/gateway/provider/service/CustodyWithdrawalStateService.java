package com.surprising.gateway.provider.service;

import com.surprising.asset.service.AssetConfigurationService;
import com.surprising.gateway.provider.model.CustodyWithdrawalModels.*;
import com.surprising.gateway.provider.repository.*;
import com.surprising.trading.api.utils.Guards;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.function.*;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 提现意图、幂等/额度、状态流转和必需动作/事件的事务入口，不承担钱包网络调用。 */
@Service
@RequiredArgsConstructor
public class CustodyWithdrawalStateService {
    private static final Set<String> RETRYABLE_STATUSES =
            Set.of("DEBIT_UNKNOWN", "BROADCAST_UNKNOWN", "REFUND_PENDING");
    private static final Set<String> LATE_BROADCAST_STATUSES =
            Set.of("SUBMITTED", "COMPLETED", "REFUNDED", "REJECTED");
    private final CustodyWithdrawalRepository repository;
    private final CustodyWithdrawalEventRepository events;
    private final CustodyWithdrawalActionRepository actions;
    private final CustodyWithdrawalFeeRepository fees;
    private final AssetConfigurationService assets;

    @Transactional
    public CreateResult createOrGet(CreateRequest request) {
        Guards.rejectIf(
                request.fees() == null
                        || request.fees().feeUnits() < 0
                        || request.fees().receivedUnits() <= 0
                        || request.amountUnits()
                                != Math.addExact(
                                        request.fees().feeUnits(), request.fees().receivedUnits()),
                "withdrawal fee snapshot does not balance");
        CreateResult existing = checkExisting(request);
        if (existing != null) return existing;
        repository.lockUserQuota(request.userId());
        existing = checkExisting(request);
        if (existing != null) return existing;
        BigDecimal dailyTotal = repository.dailyTotal(request.userId());
        Guards.rejectIf(
                dailyTotal != null
                        && dailyTotal.add(request.usdtValue()).compareTo(request.dailyLimitUsdt())
                                > 0,
                "daily withdrawal limit exceeded");
        var quote =
                assets.lockWithdrawalQuote(
                        request.assetSymbol(), request.chain(), request.amount());
        if (quote.networkId() != request.fees().networkId()
                || quote.networkRevision() != request.fees().networkRevision()
                || quote.amountUnits() != request.amountUnits()
                || quote.feeUnits() != request.fees().feeUnits()
                || quote.receivedUnits() != request.fees().receivedUnits())
            throw new IllegalArgumentException(
                    "withdrawal quote changed before intent commit; request a new quotation");
        UUID id = UUID.randomUUID();
        String status = request.requiresApproval() ? "PENDING_APPROVAL" : "PROCESSING";
        repository.insertIntent(id, request, status, Instant.now());
        WithdrawalRecord created = repository.find(id);
        events.append(
                id,
                "INTENT_CREATED",
                "USER",
                null,
                status,
                null,
                null,
                request.requestPayload(),
                "withdrawal intent created");
        return new CreateResult(created, true);
    }

    private CreateResult checkExisting(CreateRequest request) {
        WithdrawalRecord existing =
                repository.findByUserAndIdempotency(request.userId(), request.idempotencyKey());
        if (existing == null) return null;
        Guards.rejectIf(
                !existing.requestHash().equals(request.requestHash()),
                "idempotency key was reused with a different withdrawal request");
        return new CreateResult(existing, false);
    }

    @Transactional
    public void recordWebhookObservation(
            UUID id, String walletWithdrawalId, String payload, String reason) {
        recordWebhookObservation(id, walletWithdrawalId, payload, reason, null);
    }

    @Transactional
    public void recordWebhookObservation(
            UUID id,
            String walletWithdrawalId,
            String payload,
            String reason,
            String providerEventId) {
        WithdrawalRecord record = repository.find(id);
        Guards.rejectStateIf(record == null, "withdrawal intent does not exist");
        events.append(
                id,
                "WEBHOOK_IDEMPOTENT",
                "CUSTODY_WALLET",
                record.status(),
                record.status(),
                walletWithdrawalId,
                providerEventId,
                payload,
                reason);
    }

    @Transactional
    public boolean recordLateBroadcastUnknownObservation(
            UUID id,
            String walletWithdrawalId,
            String payload,
            String reason,
            String providerEventId) {
        WithdrawalRecord record = lockAndValidateWalletReference(id, walletWithdrawalId);
        if (!LATE_BROADCAST_STATUSES.contains(record.status())) return false;
        events.append(
                id,
                "WEBHOOK_IDEMPOTENT",
                "CUSTODY_WALLET",
                record.status(),
                record.status(),
                walletWithdrawalId,
                providerEventId,
                payload,
                reason);
        return true;
    }

    @Transactional
    public WithdrawalRecord findByWalletReference(
            String walletWithdrawalId, String externalReference) {
        return findByWalletReference(walletWithdrawalId, externalReference, null);
    }

    @Transactional
    public WithdrawalRecord findByWalletReference(
            String walletWithdrawalId, String externalReference, String providerEventId) {
        boolean hasWallet = Guards.hasText(walletWithdrawalId);
        boolean hasExt = Guards.hasText(externalReference);
        Guards.rejectIf(!hasWallet && !hasExt, "withdrawal webhook identifiers are required");
        if (!hasExt)
            return singleOrThrow(
                    repository.findByWalletId(walletWithdrawalId),
                    "withdrawal webhook identifiers are ambiguous");
        WithdrawalRecord record =
                singleOrThrow(
                        repository.findByExternalReference(externalReference),
                        "withdrawal webhook external reference is ambiguous");
        if (record == null || !hasWallet) return record;
        if (record.walletWithdrawalId() != null) {
            Guards.rejectStateIf(
                    !record.walletWithdrawalId().equals(walletWithdrawalId),
                    "withdrawal webhook wallet id does not match local intent");
            return record;
        }
        WithdrawalRecord owner =
                singleOrThrow(
                        repository.findByWalletId(walletWithdrawalId),
                        "withdrawal webhook wallet id is ambiguous");
        Guards.rejectStateIf(
                owner != null && !owner.withdrawalId().equals(record.withdrawalId()),
                "withdrawal webhook wallet id is already bound");
        int updated;
        try {
            updated = repository.bindWalletId(record.withdrawalId(), walletWithdrawalId);
        } catch (DataIntegrityViolationException ex) {
            throw new IllegalStateException("withdrawal webhook wallet id is already bound", ex);
        }
        if (updated == 0) {
            WithdrawalRecord current = repository.find(record.withdrawalId());
            if (current == null) return null;
            Guards.rejectStateIf(
                    current.walletWithdrawalId() != null
                            && !current.walletWithdrawalId().equals(walletWithdrawalId),
                    "withdrawal webhook wallet id does not match local intent");
        } else {
            events.append(
                    record.withdrawalId(),
                    "WALLET_ID_BOUND",
                    "CUSTODY_WALLET",
                    record.status(),
                    record.status(),
                    walletWithdrawalId,
                    providerEventId,
                    "{}",
                    "wallet withdrawal id correlated by external reference");
        }
        return repository.find(record.withdrawalId());
    }

    private static WithdrawalRecord singleOrThrow(
            List<WithdrawalRecord> rows, String ambiguousMessage) {
        Guards.rejectStateIf(rows.size() > 1, ambiguousMessage);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    @Transactional
    public WithdrawalRecord recordAdminRetry(
            UUID id, long adminUserId, String adminUsername, String reason) {
        int updated = repository.recordAdminRetryRow(id, adminUserId, adminUsername, reason);
        WithdrawalRecord record =
                requireRow(
                        id,
                        updated,
                        "withdrawal is not retryable in its current state",
                        RETRYABLE_STATUSES::contains);
        insertAdminAction(id, adminUserId, adminUsername, "RETRY", reason);
        if (updated == 1)
            events.append(
                    id,
                    "ADMIN_RETRY",
                    "ADMIN",
                    record.status(),
                    record.status(),
                    record.walletWithdrawalId(),
                    null,
                    "{}",
                    reason);
        return record;
    }

    @Transactional
    public WithdrawalRecord approve(
            UUID id, long adminUserId, String adminUsername, String reason) {
        return applyAdminDecision(
                id,
                adminUserId,
                adminUsername,
                reason,
                "APPROVE",
                "ADMIN_APPROVED",
                () -> repository.approveRow(id, adminUserId, adminUsername, reason));
    }

    @Transactional
    public WithdrawalRecord reject(UUID id, long adminUserId, String adminUsername, String reason) {
        return applyAdminDecision(
                id,
                adminUserId,
                adminUsername,
                reason,
                "REJECT",
                "ADMIN_REJECTED",
                () -> repository.rejectRow(id, adminUserId, adminUsername, reason));
    }

    private WithdrawalRecord applyAdminDecision(
            UUID id,
            long adminUserId,
            String adminUsername,
            String reason,
            String action,
            String eventType,
            IntSupplier updater) {
        WithdrawalRecord before = repository.find(id);
        int updated = updater.getAsInt();
        WithdrawalRecord record =
                requireRow(id, updated, "withdrawal is not pending approval", s -> false);
        insertAdminAction(id, adminUserId, adminUsername, action, reason);
        recordTransitionEvent(
                id,
                eventType,
                "ADMIN",
                before,
                record,
                updated,
                record.walletWithdrawalId(),
                "{}",
                reason,
                null);
        return record;
    }

    @Transactional
    public WithdrawalRecord markDebited(UUID id, String reason) {
        return applyOutcomeTransition(
                id,
                "DEBITED",
                "SPOT_ACCOUNT",
                "cannot transition withdrawal to DEBITED",
                "{}",
                reason,
                () -> repository.markDebitedRow(id));
    }

    @Transactional
    public WithdrawalRecord markDebitUnknown(UUID id, String error) {
        return applyOutcomeTransition(
                id,
                "DEBIT_UNKNOWN",
                "SPOT_ACCOUNT",
                "cannot transition withdrawal to DEBIT_UNKNOWN",
                "{}",
                error,
                () -> repository.markDebitUnknownRow(id, error));
    }

    @Transactional
    public WithdrawalRecord markSubmitted(
            UUID id, String walletResponse, String walletWithdrawalId) {
        return markSubmitted(id, walletResponse, walletWithdrawalId, null);
    }

    @Transactional
    public WithdrawalRecord markSubmitted(
            UUID id, String walletResponse, String walletWithdrawalId, String providerEventId) {
        return applyWalletTransition(
                id,
                "SUBMITTED",
                "cannot mark withdrawal submitted",
                walletWithdrawalId,
                walletResponse,
                null,
                providerEventId,
                false,
                () -> repository.markSubmittedRow(id, walletResponse, walletWithdrawalId));
    }

    @Transactional
    public WithdrawalRecord markBroadcastUnknown(UUID id, String walletResponse, String error) {
        return markBroadcastUnknown(id, walletResponse, error, null, null);
    }

    @Transactional
    public WithdrawalRecord markBroadcastUnknown(
            UUID id, String walletResponse, String error, String walletWithdrawalId) {
        return markBroadcastUnknown(id, walletResponse, error, walletWithdrawalId, null);
    }

    @Transactional
    public WithdrawalRecord markBroadcastUnknown(
            UUID id,
            String walletResponse,
            String error,
            String walletWithdrawalId,
            String providerEventId) {
        return applyWalletTransition(
                id,
                "BROADCAST_UNKNOWN",
                "cannot mark withdrawal broadcast unknown",
                walletWithdrawalId,
                walletResponse,
                error,
                providerEventId,
                false,
                () ->
                        repository.markBroadcastUnknownRow(
                                id, walletResponse, error, walletWithdrawalId));
    }

    @Transactional
    public WithdrawalRecord markCompleted(
            UUID id, String walletResponse, String walletWithdrawalId) {
        return markCompleted(id, walletResponse, walletWithdrawalId, null);
    }

    @Transactional
    public WithdrawalRecord markCompleted(
            UUID id, String walletResponse, String walletWithdrawalId, String providerEventId) {
        return applyWalletTransition(
                id,
                "COMPLETED",
                "cannot mark withdrawal completed",
                walletWithdrawalId,
                walletResponse,
                null,
                providerEventId,
                true,
                () -> repository.markCompletedRow(id, walletResponse, walletWithdrawalId));
    }

    @Transactional
    public WithdrawalRecord markFailurePending(
            UUID id, String walletResponse, String error, String walletWithdrawalId) {
        return markFailurePending(id, walletResponse, error, walletWithdrawalId, null);
    }

    @Transactional
    public WithdrawalRecord markFailurePending(
            UUID id,
            String walletResponse,
            String error,
            String walletWithdrawalId,
            String providerEventId) {
        return applyWalletTransition(
                id,
                "FAILED_PENDING",
                "cannot mark withdrawal failure pending",
                walletWithdrawalId,
                walletResponse,
                error,
                providerEventId,
                false,
                () ->
                        repository.markFailurePendingRow(
                                id, walletResponse, error, walletWithdrawalId));
    }

    @Transactional
    public WithdrawalRecord markRefundPending(UUID id, String error) {
        return markRefundPending(id, error, null);
    }

    @Transactional
    public WithdrawalRecord markRefundPending(UUID id, String error, String walletResponse) {
        return applyOutcomeTransition(
                id,
                "REFUND_PENDING",
                "RECONCILIATION",
                "cannot mark withdrawal refund pending",
                walletResponse,
                error,
                () -> repository.markRefundPendingRow(id, error, walletResponse));
    }

    @Transactional
    public WithdrawalRecord markRefunded(UUID id, String walletResponse, String reason) {
        return applyOutcomeTransition(
                id,
                "REFUNDED",
                "SPOT_ACCOUNT",
                "cannot mark withdrawal refunded",
                walletResponse,
                reason,
                () -> repository.markRefundedRow(id, walletResponse, reason));
    }

    @Transactional
    public WithdrawalRecord markRejected(UUID id, String code, String error) {
        return applyOutcomeTransition(
                id,
                "REJECTED",
                "SPOT_ACCOUNT",
                "cannot mark withdrawal rejected",
                "{}",
                error,
                () -> repository.markRejectedRow(id, code, error));
    }

    private WithdrawalRecord applyOutcomeTransition(
            UUID id,
            String targetStatus,
            String source,
            String errorMsg,
            String payload,
            String reason,
            IntSupplier updater) {
        repository.lockForOutcome(id);
        WithdrawalRecord before = repository.find(id);
        int updated = updater.getAsInt();
        WithdrawalRecord record = requireRow(id, updated, errorMsg, targetStatus::equals);
        recordTransitionEvent(
                id,
                targetStatus,
                source,
                before,
                record,
                updated,
                record == null ? null : record.walletWithdrawalId(),
                payload,
                reason,
                null);
        return record;
    }

    private WithdrawalRecord applyWalletTransition(
            UUID id,
            String targetStatus,
            String errorMsg,
            String walletWithdrawalId,
            String walletResponse,
            String reason,
            String providerEventId,
            boolean recognizeFee,
            IntSupplier updater) {
        WithdrawalRecord before = lockAndValidateWalletReference(id, walletWithdrawalId);
        int updated;
        try {
            updated = updater.getAsInt();
        } catch (DataIntegrityViolationException ex) {
            throw new IllegalStateException("wallet withdrawal id is already bound", ex);
        }
        WithdrawalRecord record = requireRow(id, updated, errorMsg, targetStatus::equals);
        if (recognizeFee) fees.recognize(record);
        recordTransitionEvent(
                id,
                targetStatus,
                "CUSTODY_WALLET",
                before,
                record,
                updated,
                walletWithdrawalId,
                walletResponse,
                reason,
                providerEventId);
        return record;
    }

    private WithdrawalRecord requireRow(
            UUID id, int updated, String message, Predicate<String> idempotentStatus) {
        WithdrawalRecord record = repository.find(id);
        if (updated == 0 && (record == null || !idempotentStatus.test(record.status())))
            throw new IllegalStateException(
                    message
                            + "; current status is "
                            + (record == null ? "missing" : record.status()));
        return record;
    }

    private WithdrawalRecord lockAndValidateWalletReference(UUID id, String walletWithdrawalId) {
        repository.lockForOutcome(id);
        WithdrawalRecord current = repository.find(id);
        Guards.rejectStateIf(current == null, "withdrawal intent does not exist");
        Guards.rejectStateIf(
                Guards.hasText(walletWithdrawalId)
                        && current.walletWithdrawalId() != null
                        && !current.walletWithdrawalId().equals(walletWithdrawalId),
                "wallet withdrawal id does not match local intent");
        return current;
    }

    private void recordTransitionEvent(
            UUID id,
            String eventType,
            String source,
            WithdrawalRecord before,
            WithdrawalRecord after,
            int updated,
            String walletWithdrawalId,
            String payload,
            String reason,
            String providerEventId) {
        if (updated == 1 && before != null && after != null)
            events.append(
                    id,
                    eventType,
                    source,
                    before.status(),
                    after.status(),
                    walletWithdrawalId,
                    providerEventId,
                    payload,
                    reason);
    }

    private void insertAdminAction(
            UUID withdrawalId,
            long adminUserId,
            String adminUsername,
            String action,
            String reason) {
        Guards.requireNonBlank(reason, "admin action reason is required");
        actions.append(withdrawalId, adminUserId, adminUsername, action, reason.trim());
    }
}
