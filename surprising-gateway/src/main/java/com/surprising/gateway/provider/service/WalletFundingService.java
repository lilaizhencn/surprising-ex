package com.surprising.gateway.provider.service;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.surprising.asset.model.AssetConfiguration.*;
import com.surprising.asset.repository.*;
import com.surprising.gateway.provider.client.CustodyWalletClient;
import com.surprising.gateway.provider.repository.UserDepositAddressRepository;
import com.surprising.trading.api.utils.Guards;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
@Slf4j
public class WalletFundingService {
    private static final long CATALOG_NANOS = TimeUnit.SECONDS.toNanos(5);

    private record CatalogCache(Map<String, List<FundingAsset>> byOperation, long loadedAt) {}

    private final AssetRepository assets;
    private final AssetNetworkRepository networks;
    private final CustodyWalletClient custody;
    private final UserDepositAddressRepository addressRepository;
    private final LongSupplier nanoTime;
    private final ReentrantLock catalogLock = new ReentrantLock();
    private volatile CatalogCache catalogCache;

    public WalletFundingService(
            AssetRepository assets, AssetNetworkRepository networks, CustodyWalletClient custody) {
        this(assets, networks, custody, null);
    }

    @Autowired
    public WalletFundingService(
            AssetRepository assets,
            AssetNetworkRepository networks,
            CustodyWalletClient custody,
            @Autowired(required = false) UserDepositAddressRepository addressRepository) {
        this(assets, networks, custody, addressRepository, System::nanoTime);
    }

    WalletFundingService(
            AssetRepository assets,
            AssetNetworkRepository networks,
            CustodyWalletClient custody,
            UserDepositAddressRepository addressRepository,
            LongSupplier nanoTime) {
        this.assets = assets;
        this.networks = networks;
        this.custody = custody;
        this.addressRepository = addressRepository;
        this.nanoTime = nanoTime;
    }

    public List<Map<String, Object>> custodyChains() {
        return custody.chains();
    }

    public Map<String, Object> createChainAddress(
            long userId, String chain, Long requestedVersion) {
        long version = requestedVersion == null ? 1L : requestedVersion;
        return resolveOrCreateChainAddress(
                userId, chain, version, version, addressRepository, custody);
    }

    public static Map<String, Object> resolveOrCreateChainAddress(
            long userId,
            String chain,
            long cacheVersion,
            Long custodyVersion,
            UserDepositAddressRepository addressRepository,
            CustodyWalletClient walletClient) {
        if (addressRepository != null) {
            var cached = addressRepository.find(userId, chain, cacheVersion);
            if (cached.isPresent()) {
                var r = cached.get();
                return Map.of(
                        "address",
                        r.address(),
                        "chain",
                        r.networkCode(),
                        "subject",
                        "user:" + userId,
                        "status",
                        "ACTIVE",
                        "addressVersion",
                        r.addressVersion(),
                        "memo",
                        r.memo());
            }
        }
        Map<String, Object> response = walletClient.createAddress(userId, chain, custodyVersion);
        if (response != null
                && addressRepository != null
                && response.get("address") instanceof String addr
                && !addr.isBlank()) {
            addressRepository.save(
                    userId,
                    chain,
                    resolveChainFamily(walletClient, chain),
                    addr,
                    Objects.toString(response.get("memo"), ""),
                    cacheVersion);
        }
        return response;
    }

    private static String resolveChainFamily(CustodyWalletClient walletClient, String chain) {
        try {
            var chains = walletClient.chains();
            if (chains != null) {
                for (var c : chains) {
                    if (chain.equals(c.get("chain")) && c.get("family") instanceof String f)
                        return f.toLowerCase(Locale.ROOT);
                }
            }
        } catch (RuntimeException ex) {
            log.warn(
                    "Failed to resolve custody chain family for {}, defaulting to generic",
                    chain,
                    ex);
        }
        return "generic";
    }

    public List<FundingAsset> catalog(String operation) {
        Guards.rejectIf(
                !Set.of("deposit", "withdraw").contains(operation), "invalid funding operation");
        var current = catalogCache;
        if (current != null && nanoTime.getAsLong() - current.loadedAt() < CATALOG_NANOS)
            return current.byOperation().get(operation);
        catalogLock.lock();
        try {
            long now = nanoTime.getAsLong();
            current = catalogCache;
            if (current != null && now - current.loadedAt() < CATALOG_NANOS)
                return current.byOperation().get(operation);
            var chains = Objects.requireNonNull(custody.chains(), "custody chains unavailable");
            var routes = networks.enabled();
            var configuredAssets = assets.list(false);
            var refreshed =
                    Map.of(
                            "deposit",
                            buildCatalog("deposit", configuredAssets, routes, chains),
                            "withdraw",
                            buildCatalog("withdraw", configuredAssets, routes, chains));
            catalogCache = new CatalogCache(refreshed, now);
            return refreshed.get(operation);
        } finally {
            catalogLock.unlock();
        }
    }

    private static List<FundingAsset> buildCatalog(
            String op, List<Asset> assets, List<Network> routes, List<Map<String, Object>> chains) {
        boolean deposit = "deposit".equals(op);
        return assets.stream()
                .filter(a ->
                        a.listed()
                                && a.visible()
                                && (deposit ? a.depositEnabled() : a.withdrawalEnabled()))
                .map(asset -> {
                    var supported = new ArrayList<FundingNetwork>();
                    for (var route : routes) {
                        if (route.assetId() != asset.assetId()
                                || !route.enabled()
                                || !(deposit ? route.depositEnabled() : route.withdrawalEnabled()))
                            continue;
                        var chain =
                                chains.stream()
                                        .filter(c ->
                                                supports(c, asset.asset(), route.networkCode(), op))
                                        .findFirst()
                                        .orElse(null);
                        if (chain == null) continue;
                        if (!(chain.get("family") instanceof String family) || family.isBlank())
                            throw new IllegalStateException(
                                    "custody network family is unavailable");
                        supported.add(new FundingNetwork(route, family));
                    }
                    return new FundingAsset(
                            asset.asset(),
                            asset.displayName(),
                            asset.aliasName(),
                            asset.assetType(),
                            asset.logoUrl(),
                            asset.displayDecimals(),
                            asset.sortOrder(),
                            List.copyOf(supported));
                })
                .filter(a -> !a.networks().isEmpty())
                .toList();
    }

    public DepositAddress depositAddress(long userId, String assetCode, String networkCode) {
        Guards.rejectIf(userId <= 0, "authenticated user required");
        var asset =
                assets.byAccountingCode(assetCode)
                        .filter(a -> a.listed() && a.depositEnabled())
                        .orElseThrow(() ->
                                new IllegalArgumentException(
                                        "asset is not supported for deposits"));
        var route =
                networks.list(asset.assetId()).stream()
                        .filter(n ->
                                n.networkCode().equals(networkCode)
                                        && n.enabled()
                                        && n.depositEnabled())
                        .findFirst()
                        .orElseThrow(() ->
                                new IllegalArgumentException(
                                        "deposit network is disabled or does not belong to this"
                                                + " asset"));
        Guards.rejectIf(route.maintenanceMode(), "deposit network is currently under maintenance");
        if (addressRepository != null) {
            var cached = addressRepository.find(userId, route.networkCode(), 1L);
            if (cached.isPresent())
                return new DepositAddress(
                        asset.asset(),
                        route.networkCode(),
                        cached.get().address(),
                        cached.get().memo());
        }
        var chainConfig =
                custody.chains().stream()
                        .filter(c -> supports(c, asset.asset(), route.networkCode(), "deposit"))
                        .findFirst()
                        .orElseThrow(() ->
                                new IllegalStateException(
                                        "custody does not support this deposit network and asset"));
        String family =
                chainConfig.get("family") instanceof String f
                        ? f.toLowerCase(Locale.ROOT)
                        : "generic";
        var response = custody.createAddress(userId, route.networkCode(), 1L);
        if (response == null
                || !(response.get("address") instanceof String addr)
                || addr.isBlank()
                || !route.networkCode().equals(response.get("chain"))
                || !custody.subject(userId).equals(response.get("subject"))
                || !"ACTIVE".equals(response.get("status")))
            throw new IllegalStateException(
                    "custody returned an invalid or inactive deposit address");
        String memo = Objects.toString(response.get("memo"), "");
        if (addressRepository != null)
            addressRepository.save(userId, route.networkCode(), family, addr, memo, 1L);
        return new DepositAddress(asset.asset(), route.networkCode(), addr, memo);
    }

    public void validateNetwork(int assetId, NetworkRequest request) {
        Guards.requireNonNull(request, "network configuration is required");
        if (!Boolean.TRUE.equals(request.enabled())
                || (!request.depositEnabled() && !request.withdrawalEnabled())) return;
        var asset =
                assets.find(assetId)
                        .orElseThrow(() -> new IllegalArgumentException("asset not found"));
        var chains = custody.chains();
        for (String op : List.of("deposit", "withdraw")) {
            if (("deposit".equals(op) ? request.depositEnabled() : request.withdrawalEnabled())
                    && chains.stream()
                            .noneMatch(c -> supports(c, asset.asset(), request.networkCode(), op)))
                throw new IllegalArgumentException(
                        "network or asset is not enabled in custody for " + op);
        }
    }

    private static boolean supports(
            Map<String, Object> chain, String asset, String network, String operation) {
        return network.equals(chain.get("chain"))
                && Boolean.TRUE.equals(chain.get("enabled"))
                && "ACTIVE".equals(chain.get("status"))
                && Boolean.TRUE.equals(
                        chain.get(
                                "deposit".equals(operation) ? "scanEnabled" : "withdrawalEnabled"))
                && chain.get("assetSymbols") instanceof Collection<?> symbols
                && symbols.contains(asset);
    }

    public record FundingAsset(
            String asset,
            String displayName,
            String aliasName,
            String assetType,
            String logoUrl,
            int displayDecimals,
            int sortOrder,
            List<FundingNetwork> networks) {
        public FundingAsset(
                String asset, String displayName, String logoUrl, List<FundingNetwork> networks) {
            this(asset, displayName, "", "CRYPTO", logoUrl, 4, 100, networks);
        }
    }

    public record FundingNetwork(@JsonUnwrapped Network configuration, String family) {}

    public record DepositAddress(String asset, String network, String address, String memo) {}
}
