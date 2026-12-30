package com.surprising.gateway.provider.subaccount.service;

import com.surprising.account.api.model.AccountApiModels.*;
import com.surprising.account.api.model.GatewayAccountModels.ProductTransferOperationRequest;
import com.surprising.account.provider.service.*;
import com.surprising.gateway.provider.auth.model.AuthModels.AuthenticatedUser;
import com.surprising.gateway.provider.auth.service.AuthPersistenceService;
import com.surprising.gateway.provider.auth.state.AuthStateSync;
import com.surprising.gateway.provider.product.GatewayProductServices;
import com.surprising.gateway.provider.subaccount.model.*;
import com.surprising.gateway.provider.subaccount.model.SubAccountModels.*;
import com.surprising.gateway.provider.subaccount.repository.SubAccountRepository;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Slf4j
public class SubAccountService {
    public static final int MAX_SUB_ACCOUNTS_PER_MASTER = 10;

    private final SubAccountRepository subAccountRepository;
    private final AuthPersistenceService authPersistenceService;
    private final GatewayProductServices products;
    private final AccountCommandGateway accountCommandGateway;
    private AuthStateSync authStateSync;
    private final AccountService accountService;
    private final AtomicLong transferSequence = new AtomicLong(0);

    public SubAccountService(
            SubAccountRepository subAccountRepository,
            AuthPersistenceService authPersistenceService,
            GatewayProductServices products) {
        this(subAccountRepository, authPersistenceService, products, null);
    }

    @Autowired
    public SubAccountService(
            SubAccountRepository subAccountRepository,
            AuthPersistenceService authPersistenceService,
            GatewayProductServices products,
            @Autowired(required = false) AuthStateSync authStateSync) {
        this.subAccountRepository = subAccountRepository;
        this.authPersistenceService = authPersistenceService;
        this.products = products;
        this.accountCommandGateway = null;
        this.accountService = null;
        this.authStateSync = authStateSync;
    }

    public SubAccountService(
            SubAccountRepository subAccountRepository,
            AuthPersistenceService authPersistenceService,
            AccountCommandGateway accountCommandGateway) {
        this(subAccountRepository, authPersistenceService, accountCommandGateway, null);
    }

    public SubAccountService(
            SubAccountRepository subAccountRepository,
            AuthPersistenceService authPersistenceService,
            AccountCommandGateway accountCommandGateway,
            AccountService accountService) {
        this.subAccountRepository = subAccountRepository;
        this.authPersistenceService = authPersistenceService;
        this.products = null;
        this.accountCommandGateway = accountCommandGateway;
        this.accountService = accountService;
    }

    public void setAuthStateSync(AuthStateSync authStateSync) {
        this.authStateSync = authStateSync;
    }

    private void publishUser(long userId) {
        if (authStateSync != null) authStateSync.reloadUser(userId);
    }

    /** 主账户创建子账户。 */
    @Transactional
    public SubAccountRecord createSubAccount(long parentUserId, CreateSubAccountRequest request) {
        Guards.rejectIf(parentUserId <= 0, "parentUserId must be positive");
        Guards.rejectIf(
                request == null || Guards.isBlank(request.subAccountName()),
                "subAccountName is required");
        List<SubAccountRecord> existingSubAccounts = subAccountRepository.listByParent(parentUserId);
        Guards.rejectIf(
                existingSubAccounts.size() >= MAX_SUB_ACCOUNTS_PER_MASTER,
                "MAX_SUB_ACCOUNTS_REACHED");
        // 格式化子账号用户名：sub_<parent>_<name>
        String subUsername =
                "sub_" + parentUserId + "_" + request.subAccountName().trim().toLowerCase();
        // 截取保证符合长度规则
        if (subUsername.length() > 32) {
            subUsername = subUsername.substring(0, 32);
        }
        Instant now = Instant.now();
        // 自动创建子账号用户，初始随机哈希
        String dummyHash =
                "$2a$10$"
                        + UUID.randomUUID().toString().replace("-", "").substring(0, 22)
                        + "SubAccountP@ss";
        AuthenticatedUser subUser =
                authPersistenceService.createUser(subUsername, null, dummyHash, now);
        String perms =
                Guards.hasText(request.permissions())
                        ? request.permissions()
                        : "TRADE_SPOT,TRADE_CONTRACT";
        SubAccountRecord record =
                subAccountRepository.createRelation(
                        parentUserId, subUser.userId(), request.subAccountName().trim(), perms);
        publishUser(subUser.userId());
        log.info(
                "SubAccount created: parentUserId={}, subUserId={}, name={}",
                parentUserId,
                subUser.userId(),
                request.subAccountName());
        return record;
    }

    /** 查询主账户下的所有子账户列表。 */
    public List<SubAccountRecord> listSubAccounts(long parentUserId) {
        Guards.rejectIf(parentUserId <= 0, "parentUserId must be positive");
        return subAccountRepository.listByParent(parentUserId);
    }

    public List<SubAccountRecord> adminListSubAccounts(
            Long masterUserId, String status, int limit) {
        Guards.rejectIf(masterUserId != null && masterUserId <= 0, "masterUserId must be positive");
        String normalizedStatus =
                Guards.isBlank(status) ? null : status.trim().toUpperCase(Locale.ROOT);
        Guards.rejectIf(
                normalizedStatus != null && !Set.of("ACTIVE", "FROZEN").contains(normalizedStatus),
                () -> "unsupported sub-account status: " + status);
        return subAccountRepository.listForAdmin(masterUserId, normalizedStatus, limit);
    }

    @Transactional
    public SubAccountRecord adminUpdateStatus(long subUserId, String status) {
        Guards.rejectIf(subUserId <= 0, "subUserId must be positive");
        String normalized = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
        Guards.rejectIf(
                !Set.of("ACTIVE", "FROZEN").contains(normalized),
                "status must be ACTIVE or FROZEN");
        subAccountRepository
                .findBySubUserId(subUserId)
                .orElseThrow(
                        () -> new IllegalArgumentException("SubAccount not found: " + subUserId));
        subAccountRepository.updateStatusBySubUserId(subUserId, normalized);
        publishUser(subUserId);
        return subAccountRepository
                .findBySubUserId(subUserId)
                .orElseThrow(() ->
                        new IllegalStateException(
                                "SubAccount disappeared after update: " + subUserId));
    }

    /** 主子账户间资产 0 手续费秒级划转。 */
    public SubAccountTransferResponse transfer(
            long parentUserId, SubAccountTransferRequest request) {
        Guards.rejectIf(parentUserId <= 0, "parentUserId must be positive");
        if (request == null
                || request.subUserId() <= 0
                || request.amountUnits() <= 0
                || Guards.isBlank(request.asset())) {
            throw new IllegalArgumentException(
                    "valid subUserId, asset, and amountUnits are required");
        }
        // 校验父子关系
        SubAccountRecord relation =
                subAccountRepository
                        .findRelation(parentUserId, request.subUserId())
                        .orElseThrow(() ->
                                new IllegalArgumentException(
                                        "SubAccount not found for this parent user"));
        Guards.rejectStateIf(
                !"ACTIVE".equalsIgnoreCase(relation.status()), "SubAccount is not active");
        long fromUserId = request.fromParentToSub() ? parentUserId : request.subUserId();
        long toUserId = request.fromParentToSub() ? request.subUserId() : parentUserId;
        ProductLine productLine =
                request.productLine() != null ? request.productLine() : ProductLine.SPOT;
        AccountType accountType = accountTypeFor(productLine);
        String asset = request.asset().trim().toUpperCase(Locale.ROOT);
        long transferId = nextTransferId();
        String refId = "sub-xfer-" + UUID.randomUUID().toString().substring(0, 8);
        ProductTransferOperationRequest opRequest =
                new ProductTransferOperationRequest(
                        transferId,
                        fromUserId,
                        productLine,
                        productLine,
                        accountType,
                        accountType,
                        asset,
                        request.amountUnits(),
                        refId,
                        "SUB_ACCOUNT_INTERNAL_TRANSFER",
                        toUserId);
        AccountCommandGateway gateway =
                this.accountCommandGateway != null
                        ? this.accountCommandGateway
                        : products.service(productLine, AccountCommandGateway.class);
        // 1. 出账方扣除
        gateway.transferOut(opRequest);
        try {
            // 2. 入账方到账
            gateway.transferIn(opRequest);
            // 3. 终态确认
            gateway.completeTransfer(opRequest);
        } catch (RuntimeException ex) {
            log.error(
                    "SubAccount transfer failed after transferOut: transferId={}, refId={},"
                            + " productLine={}, from={}, to={}, asset={}, amount={}, error={}",
                    transferId,
                    refId,
                    productLine,
                    fromUserId,
                    toUserId,
                    asset,
                    request.amountUnits(),
                    ex.getMessage(),
                    ex);
            throw ex;
        }
        log.info(
                "SubAccount transfer success: transferId={}, refId={}, productLine={}, from={},"
                        + " to={}, asset={}, amount={}",
                transferId,
                refId,
                productLine,
                fromUserId,
                toUserId,
                asset,
                request.amountUnits());
        return new SubAccountTransferResponse(
                refId,
                fromUserId,
                toUserId,
                asset,
                request.amountUnits(),
                "SUCCESS",
                Instant.now());
    }

    private long nextTransferId() {
        long candidate =
                (System.currentTimeMillis() << 12) | (transferSequence.incrementAndGet() & 0xFFFL);
        return candidate > 0 ? candidate : transferSequence.incrementAndGet();
    }

    private static AccountType accountTypeFor(ProductLine productLine) {
        return switch (productLine) {
            case SPOT -> AccountType.SPOT;
            case LINEAR_PERPETUAL -> AccountType.USDT_PERPETUAL;
            case INVERSE_PERPETUAL -> AccountType.COIN_PERPETUAL;
            case LINEAR_DELIVERY -> AccountType.USDT_DELIVERY;
            case INVERSE_DELIVERY -> AccountType.COIN_DELIVERY;
            case OPTION -> AccountType.OPTION;
        };
    }

    public SubAccountRecord requireOwnedRelation(long parentUserId, long subUserId) {
        Guards.rejectIf(
                parentUserId <= 0 || subUserId <= 0, "parentUserId and subUserId must be positive");
        return subAccountRepository
                .findRelation(parentUserId, subUserId)
                .orElseThrow(() ->
                        new IllegalArgumentException("SubAccount not found for this parent user"));
    }

    /** 主账号冻结或解冻自己的子账号，并立即发布到 Valkey。 */
    @Transactional
    public SubAccountRecord updateStatus(long parentUserId, long subUserId, String status) {
        requireOwnedRelation(parentUserId, subUserId);
        String normalized = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
        Guards.rejectIf(
                !Set.of("ACTIVE", "FROZEN").contains(normalized),
                "status must be ACTIVE or FROZEN");
        subAccountRepository.updateStatus(parentUserId, subUserId, normalized);
        publishUser(subUserId);
        return requireOwnedRelation(parentUserId, subUserId);
    }

    /** 主账号查看某个子账号的产品余额；冻结子账号也可以看。 */
    public ProductBalanceQueryResponse assets(
            long parentUserId, long subUserId, AccountType accountType) {
        requireOwnedRelation(parentUserId, subUserId);
        AccountType type = accountType == null ? AccountType.SPOT : accountType;
        if (accountService != null) {
            return accountService.productBalances(subUserId, type);
        }
        if (products != null) {
            ProductLine product = type.productLine().orElse(ProductLine.SPOT);
            if (products.disabled().contains(product)) {
                return new ProductBalanceQueryResponse(0, List.of());
            }
            return products.service(product, AccountService.class).productBalances(subUserId, type);
        }
        throw new IllegalStateException("account service is not available");
    }
}
