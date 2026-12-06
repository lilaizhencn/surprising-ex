package com.surprising.gateway.provider.service;

import com.surprising.account.api.model.AccountApiModels.AccountType;
import com.surprising.account.api.model.GatewayAccountModels.ProductTransferOperationRequest;
import com.surprising.account.provider.exception.AccountCommandRejectedException;
import com.surprising.account.provider.service.AccountCommandGateway;
import com.surprising.gateway.provider.auth.repository.GatewayUserRepository;
import com.surprising.gateway.provider.model.GatewayModels.*;
import com.surprising.gateway.provider.product.GatewayProductServices;
import com.surprising.gateway.provider.support.Sha256Digests;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
@Slf4j
public final class ProductTransferService {
    private final AtomicInteger nextReconciliationLine = new AtomicInteger();
    private final GatewayProductServices products;
    private final GatewayUserRepository users;

    public ProductTransferService(GatewayProductServices products) {
        this(products, null);
    }

    @Autowired
    public ProductTransferService(GatewayProductServices products, GatewayUserRepository users) {
        this.products = products;
        this.users = users;
    }

    public ProductTransferResult transfer(ProductTransferCommand command) {
        validate(command);
        if (command.recipientUserId() != command.userId()) {
            if (users == null
                    || users.find(command.userId())
                            .filter(u ->
                                    "NORMAL".equals(u.status())
                                            || "TRADE_DISABLED".equals(u.status()))
                            .isEmpty())
                throw new IllegalArgumentException(
                        "sender is unavailable or transfers are disabled");
            if (users.find(command.recipientUserId())
                    .filter(u -> "NORMAL".equals(u.status()))
                    .isEmpty()) throw new IllegalArgumentException("recipient is unavailable");
        }
        return executeCommittedTransfer(command);
    }

    public ProductTransferResult executeCommittedTransfer(ProductTransferCommand command) {
        validate(command);
        Instant startedAt = Instant.now();
        var op = operation(command);
        var debitFailure =
                runStep(
                        op,
                        command,
                        startedAt,
                        ProductTransferStatus.FAILED,
                        "SOURCE_DEBIT_REJECTED",
                        ProductTransferStatus.PENDING,
                        "SOURCE_DEBIT_UNKNOWN",
                        () -> {
                            products.requireEnabled(op.sourceProductLine());
                            products.requireEnabled(op.targetProductLine());
                            products.service(op.sourceProductLine(), AccountCommandGateway.class)
                                    .transferOut(op);
                        });
        return debitFailure != null ? debitFailure : forward(op, command, startedAt);
    }

    public int reconcile(int limit) {
        Guards.rejectIf(limit <= 0, "reconciliation limit must be positive");
        ProductLine[] lines = ProductLine.values();
        int start = nextReconciliationLine.getAndUpdate(v -> (v + 1) % lines.length);
        int processed = 0;
        for (int offset = 0; offset < lines.length && processed < limit; offset++) {
            ProductLine line = lines[(start + offset) % lines.length];
            int allowance =
                    Math.min(256, Math.max(1, (limit - processed) / (lines.length - offset)));
            List<ProductTransferOperationRequest> pending;
            try {
                pending =
                        products.enabled().contains(line)
                                ? products.service(line, AccountCommandGateway.class)
                                        .pendingTransfers(allowance)
                                : List.of();
            } catch (RuntimeException ex) {
                log.warn("Pending transfer scan failed productLine={}", line, ex);
                continue;
            }
            for (var op : pending) {
                if (processed == limit) break;
                processed++;
                try {
                    forward(op, command(op), Instant.now());
                } catch (RuntimeException ex) {
                    log.warn(
                            "Pending transfer retry failed productLine={} transferId={}",
                            line,
                            op.transferId(),
                            ex);
                }
            }
        }
        return processed;
    }

    private ProductTransferResult forward(
            ProductTransferOperationRequest op, ProductTransferCommand command, Instant startedAt) {
        var creditFailure =
                runStep(
                        op,
                        command,
                        startedAt,
                        ProductTransferStatus.SOURCE_DEBITED,
                        "TARGET_CREDIT_PENDING",
                        ProductTransferStatus.SOURCE_DEBITED,
                        "TARGET_CREDIT_PENDING",
                        () -> {
                            products.requireEnabled(op.sourceProductLine());
                            products.requireEnabled(op.targetProductLine());
                            products.service(op.targetProductLine(), AccountCommandGateway.class)
                                    .transferIn(op);
                        });
        if (creditFailure != null) return creditFailure;
        var completeFailure =
                runStep(
                        op,
                        command,
                        startedAt,
                        ProductTransferStatus.SOURCE_DEBITED,
                        "SOURCE_COMPLETION_PENDING",
                        ProductTransferStatus.SOURCE_DEBITED,
                        "SOURCE_COMPLETION_PENDING",
                        () ->
                                products.service(
                                                op.sourceProductLine(), AccountCommandGateway.class)
                                        .completeTransfer(op));
        return completeFailure != null
                ? completeFailure
                : ProductTransferResult.from(
                        op.transferId(),
                        command,
                        ProductTransferStatus.COMPLETED,
                        null,
                        null,
                        startedAt);
    }

    private ProductTransferResult runStep(
            ProductTransferOperationRequest op,
            ProductTransferCommand cmd,
            Instant startedAt,
            ProductTransferStatus rejectStatus,
            String rejectCode,
            ProductTransferStatus unknownStatus,
            String unknownCode,
            Runnable action) {
        try {
            action.run();
            return null;
        } catch (AccountCommandRejectedException ex) {
            return ProductTransferResult.from(
                    op.transferId(), cmd, rejectStatus, rejectCode, ex.errorCode(), startedAt);
        } catch (IllegalArgumentException ex) {
            return ProductTransferResult.from(
                    op.transferId(), cmd, rejectStatus, rejectCode, ex.getMessage(), startedAt);
        } catch (RuntimeException ex) {
            return ProductTransferResult.from(
                    op.transferId(),
                    cmd,
                    unknownStatus,
                    unknownCode,
                    "account transfer outcome is unknown",
                    startedAt);
        }
    }

    private ProductTransferOperationRequest operation(ProductTransferCommand c) {
        ProductLine src = productLine(c.sourceAccountType()),
                tgt = productLine(c.targetAccountType());
        Guards.rejectIf(
                src == tgt && c.userId() == c.recipientUserId(),
                "source and target are the same account");
        return new ProductTransferOperationRequest(
                transferId(c.userId(), c.idempotencyKey()),
                c.userId(),
                src,
                tgt,
                c.sourceAccountType(),
                c.targetAccountType(),
                c.asset().trim().toUpperCase(Locale.ROOT),
                c.amountUnits(),
                c.referenceId().trim(),
                c.reason() == null ? "" : c.reason().trim(),
                c.recipientUserId());
    }

    private static ProductTransferCommand command(ProductTransferOperationRequest op) {
        return new ProductTransferCommand(
                op.userId(),
                Long.toString(op.transferId()),
                op.sourceAccountType(),
                op.targetAccountType(),
                op.asset(),
                op.amountUnits(),
                op.referenceId(),
                op.reason(),
                op.recipientUserId());
    }

    private static long transferId(long userId, String key) {
        byte[] digest = Sha256Digests.bytes(userId + ":" + key.trim());
        long value = ByteBuffer.wrap(digest).order(ByteOrder.BIG_ENDIAN).getLong() & Long.MAX_VALUE;
        return value == 0 ? 1 : value;
    }

    static ProductLine productLine(AccountType accountType) {
        return accountType == AccountType.FUNDING
                ? ProductLine.SPOT
                : accountType
                        .productLine()
                        .orElseThrow(() ->
                                new IllegalArgumentException(
                                        "unsupported account type: " + accountType));
    }

    private static void validate(ProductTransferCommand command) {
        Guards.rejectIf(
                command == null || command.userId() <= 0 || command.recipientUserId() <= 0,
                "userId is required");
        Guards.rejectIf(command.amountUnits() <= 0, "amount must be positive");
    }
}
