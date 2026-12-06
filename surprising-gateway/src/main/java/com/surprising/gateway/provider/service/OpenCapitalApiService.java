package com.surprising.gateway.provider.service;

import com.surprising.account.api.model.AccountApiModels.*;
import com.surprising.account.provider.service.AccountService;
import com.surprising.asset.model.AssetConfiguration.*;
import com.surprising.asset.repository.*;
import com.surprising.gateway.provider.auth.service.*;
import com.surprising.gateway.provider.client.CustodyWalletClient;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.gateway.provider.repository.UserDepositAddressRepository;
import com.surprising.trading.api.utils.Guards;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class OpenCapitalApiService {
    private static final Map<String, AccountType[]> TRANSFER_ROUTES =
            Map.of(
                    "MAIN_UMFUTURE",
                    new AccountType[] {AccountType.FUNDING, AccountType.USDT_PERPETUAL},
                    "UMFUTURE_MAIN",
                    new AccountType[] {AccountType.USDT_PERPETUAL, AccountType.FUNDING},
                    "MAIN_CM",
                    new AccountType[] {AccountType.FUNDING, AccountType.COIN_PERPETUAL},
                    "CM_MAIN",
                    new AccountType[] {AccountType.COIN_PERPETUAL, AccountType.FUNDING},
                    "MAIN_CMFUTURE",
                    new AccountType[] {AccountType.FUNDING, AccountType.COIN_PERPETUAL},
                    "CMFUTURE_MAIN",
                    new AccountType[] {AccountType.COIN_PERPETUAL, AccountType.FUNDING},
                    "MAIN_SPOT",
                    new AccountType[] {AccountType.FUNDING, AccountType.SPOT},
                    "SPOT_MAIN",
                    new AccountType[] {AccountType.SPOT, AccountType.FUNDING});
    private final GatewayProperties properties;
    private final AccountService accountService;
    private final SensitiveActionVerificationService verificationService;
    private final ComplianceService complianceService;
    private final CustodyWalletClient custodyWalletClient;
    private final CustodyWithdrawalService withdrawalService;
    private final UserDepositAddressRepository depositAddressRepository;
    private final AssetRepository assetRepository;
    private final AssetNetworkRepository networkRepository;
    private final OpenApiSupport support;

    @Autowired
    public OpenCapitalApiService(
            GatewayProperties properties,
            @Autowired(required = false) AccountService accountService,
            SensitiveActionVerificationService verificationService,
            ComplianceService complianceService,
            CustodyWalletClient custodyWalletClient,
            CustodyWithdrawalService withdrawalService,
            @Autowired(required = false) UserDepositAddressRepository depositAddressRepository,
            @Autowired(required = false) AssetRepository assetRepository,
            @Autowired(required = false) AssetNetworkRepository networkRepository,
            OpenApiSupport support) {
        this.properties = properties;
        this.accountService = accountService;
        this.verificationService = verificationService;
        this.complianceService = complianceService;
        this.custodyWalletClient = custodyWalletClient;
        this.withdrawalService = withdrawalService;
        this.depositAddressRepository = depositAddressRepository;
        this.assetRepository = assetRepository;
        this.networkRepository = networkRepository;
        this.support = support;
    }

    public ResponseEntity<byte[]> transfer(HttpServletRequest request, byte[] body) {
        Map<String, Object> params = support.parameters(request, body);
        long userId = support.authenticate(request, "TRADE", body);
        String type = support.required(params, "type").toUpperCase(Locale.ROOT);
        AccountType[] pair = TRANSFER_ROUTES.get(type);
        Guards.requireNonNull(pair, "unsupported transfer type");
        String asset = support.required(params, "asset");
        var scale = properties.getBinanceApi().scale(asset);
        String key =
                support.idempotencyKey(
                        params,
                        request,
                        "clientTranId or Idempotency-Key is required",
                        "clientTranId",
                        "clientOrderId");
        var result =
                accountService.transfer(
                        new ProductTransferRequest(
                                userId,
                                pair[0],
                                pair[1],
                                asset.toUpperCase(Locale.ROOT),
                                support.decimalUnits(
                                        support.required(params, "amount"),
                                        scale.getQuantityScale()),
                                key,
                                "binance asset transfer"));
        return support.json(HttpStatus.OK, Map.of("tranId", result.transferId()));
    }

    public ResponseEntity<byte[]> depositAddress(HttpServletRequest request) {
        long userId = support.authenticate(request, "READ");
        String chain = support.requiredParameter(request, "network");
        String coin = support.requiredParameter(request, "coin");
        Map<String, Object> result =
                WalletFundingService.resolveOrCreateChainAddress(
                        userId, chain, 1L, null, depositAddressRepository, custodyWalletClient);
        return support.json(
                HttpStatus.OK,
                Map.of(
                        "coin",
                        coin,
                        "address",
                        result == null ? "" : support.stringValue(result.get("address")),
                        "tag",
                        result == null ? "" : support.stringValue(result.get("memo")),
                        "url",
                        ""));
    }

    public ResponseEntity<byte[]> depositHistory(HttpServletRequest request) {
        long userId = support.authenticate(request, "READ");
        return support.json(
                HttpStatus.OK,
                custodyWalletClient.deposits(
                        userId,
                        request.getParameter("network"),
                        request.getParameter("coin"),
                        support.capped(request.getParameter("limit"))));
    }

    public ResponseEntity<byte[]> capitalConfig(HttpServletRequest request) {
        support.authenticate(request, "READ");
        if (!properties.getCustodyWallet().isEnabled())
            return support.json(HttpStatus.OK, List.of());
        List<Map<String, Object>> custodyChains = custodyWalletClient.chains();
        if (assetRepository != null && networkRepository != null) {
            List<Asset> dbAssets = assetRepository.list(false);
            if (!dbAssets.isEmpty())
                return support.json(
                        HttpStatus.OK,
                        dbCapitalConfig(dbAssets, networkRepository.enabled(), custodyChains));
        }
        return support.json(HttpStatus.OK, fallbackCapitalConfig(custodyChains));
    }

    private List<Map<String, Object>> dbCapitalConfig(
            List<Asset> dbAssets,
            List<Network> enabledRoutes,
            List<Map<String, Object>> custodyChains) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (Asset asset : dbAssets) {
            if (!asset.listed() || !asset.visible()) continue;
            List<Map<String, Object>> networkList = new ArrayList<>();
            for (Network route : enabledRoutes) {
                if (route.assetId() != asset.assetId()) continue;
                Map<String, Object> chain =
                        custodyChains.stream()
                                .filter(c ->
                                        route.networkCode().equals(c.get("chain"))
                                                && Boolean.TRUE.equals(c.get("enabled"))
                                                && c.get("assetSymbols") instanceof Collection<?> s
                                                && s.contains(asset.asset()))
                                .findFirst()
                                .orElse(null);
                if (chain == null) continue;
                networkList.add(networkEntry(asset, route, chain));
            }
            if (!networkList.isEmpty()) {
                Map<String, Object> coin = new LinkedHashMap<>();
                coin.put("coin", asset.asset());
                coin.put("name", asset.displayName());
                coin.put("trading", asset.tradingEnabled());
                coin.put("depositAllEnable", asset.depositEnabled());
                coin.put("withdrawAllEnable", asset.withdrawalEnabled());
                coin.put("networkList", networkList);
                items.add(coin);
            }
        }
        return items;
    }

    private static Map<String, Object> networkEntry(Asset a, Network r, Map<String, Object> c) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("coin", a.asset());
        n.put("network", r.networkCode());
        n.put("name", r.displayName());
        n.put("tokenStandard", r.tokenStandard());
        n.put("isDefault", r.isDefault());
        n.put(
                "depositEnable",
                a.depositEnabled()
                        && r.depositEnabled()
                        && Boolean.TRUE.equals(c.get("scanEnabled"))
                        && !r.maintenanceMode());
        n.put(
                "withdrawEnable",
                a.withdrawalEnabled()
                        && r.withdrawalEnabled()
                        && Boolean.TRUE.equals(c.get("withdrawalEnabled"))
                        && !r.maintenanceMode());
        n.put("busy", r.maintenanceMode());
        n.put("withdrawFee", plain(r.withdrawalFee()));
        n.put("withdrawMin", plain(r.minWithdrawal()));
        n.put("withdrawMax", r.maxWithdrawal() == null ? "0" : plain(r.maxWithdrawal()));
        n.put("depositMin", plain(r.minDeposit()));
        n.put("minConfirm", r.confirmations());
        n.put("unLockConfirm", r.unlockConfirmations());
        n.put("sameAddress", r.memoRequired());
        n.put("addressRegex", r.addressRegex());
        n.put("memoRegex", r.memoRegex());
        n.put("contractAddress", r.contractAddress());
        n.put("estimatedArrivalTime", r.estimatedArrivalMinutes());
        n.put("specialTips", r.specialTips());
        return n;
    }

    private static String plain(BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }

    private List<Map<String, Object>> fallbackCapitalConfig(
            List<Map<String, Object>> custodyChains) {
        Map<String, List<Map<String, Object>>> byAsset = new LinkedHashMap<>();
        for (Map<String, Object> chain : custodyChains) {
            String network = support.stringValue(chain.get("chain"));
            if (!Boolean.TRUE.equals(chain.get("enabled"))
                    || network.isBlank()
                    || !(chain.get("assetSymbols") instanceof List<?> assetList)) continue;
            boolean withdrawEnabled = Boolean.TRUE.equals(chain.get("withdrawalEnabled"));
            for (Object asset : assetList) {
                String norm = String.valueOf(asset).trim().toUpperCase(Locale.ROOT);
                if (norm.isBlank()) continue;
                var list = byAsset.computeIfAbsent(norm, k -> new ArrayList<>());
                list.add(
                        Map.of(
                                "coin",
                                norm,
                                "network",
                                network.toUpperCase(Locale.ROOT),
                                "depositEnable",
                                true,
                                "withdrawEnable",
                                withdrawEnabled,
                                "isDefault",
                                list.isEmpty()));
            }
        }
        return byAsset.entrySet().stream()
                .map(e ->
                        Map.<String, Object>of(
                                "coin",
                                e.getKey(),
                                "name",
                                e.getKey(),
                                "networkList",
                                e.getValue()))
                .toList();
    }

    public ResponseEntity<byte[]> withdrawQuote(HttpServletRequest request, byte[] body) {
        support.authenticate(request, "WITHDRAW", body);
        var params = support.parameters(request, body);
        return support.json(
                HttpStatus.OK,
                withdrawalService.quote(
                        support.required(params, "coin"),
                        support.required(params, "network"),
                        support.required(params, "amount")));
    }

    public ResponseEntity<byte[]> withdraw(HttpServletRequest request, byte[] body) {
        Map<String, Object> params = support.parameters(request, body);
        String apiKeyHeader = request.getHeader("X-MBX-APIKEY");
        boolean apiKeyRequest = Guards.hasText(apiKeyHeader);
        long userId = support.authenticate(request, "WITHDRAW", body);
        String key =
                support.idempotencyKey(
                        params,
                        request,
                        "withdrawOrderId or Idempotency-Key is required",
                        "withdrawOrderId",
                        "clientOrderId");
        var intent =
                new CustodyWithdrawalService.WithdrawalRequest(
                        null,
                        support.required(params, "network"),
                        support.required(params, "coin"),
                        support.required(params, "address"),
                        support.required(params, "amount"),
                        null,
                        Long.parseLong(support.required(params, "networkRevision")));
        var result = withdrawalService.replay(userId, key, intent);
        if (result == null) {
            if (!verificationService.verify(
                    userId,
                    apiKeyRequest ? "API_WITHDRAWAL" : "WITHDRAWAL",
                    request.getHeader("X-Security-Email-Code"),
                    request.getHeader("X-Security-TOTP-Code"),
                    Instant.now()))
                throw new ResponseStatusException(
                        HttpStatus.PRECONDITION_REQUIRED,
                        "security verification is required or invalid");
            if (!support.isKycVerified(complianceService.kyc(userId)))
                throw new ResponseStatusException(
                        HttpStatus.PRECONDITION_REQUIRED,
                        "verified KYC is required for withdrawals");
            complianceService.requireWithdrawalEligibility(userId);
            result = withdrawalService.submit(userId, key, intent);
        }
        return support.json(
                HttpStatus.OK,
                Map.of(
                        "id",
                        result.walletWithdrawalId() == null
                                ? result.withdrawalId().toString()
                                : result.walletWithdrawalId(),
                        "withdrawalId",
                        result.withdrawalId().toString(),
                        "status",
                        result.status(),
                        "msg",
                        "success",
                        "success",
                        true,
                        "amount",
                        result.amount(),
                        "platformFee",
                        result.fee(),
                        "receivedAmount",
                        result.receivedAmount()));
    }

    public ResponseEntity<byte[]> withdrawHistory(HttpServletRequest request) {
        long userId = support.authenticate(request, "READ");
        return support.json(
                HttpStatus.OK,
                withdrawalService.history(
                        userId,
                        request.getParameter("network"),
                        request.getParameter("coin"),
                        support.capped(request.getParameter("limit"))));
    }
}
