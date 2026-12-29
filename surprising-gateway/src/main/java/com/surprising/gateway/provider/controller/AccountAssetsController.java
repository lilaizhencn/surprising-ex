package com.surprising.gateway.provider.controller;

import com.surprising.account.api.model.*;
import com.surprising.account.api.model.AccountApiModels.*;
import com.surprising.account.api.model.GatewayAccountModels.*;
import com.surprising.account.provider.service.AccountService;
import com.surprising.gateway.provider.auth.model.OperatingUser;
import com.surprising.gateway.provider.product.*;
import com.surprising.product.api.ProductLine;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** 资产只读入口：先核对本人和产品归属；未启用产品为空，已启用产品沿用实时查询。 */
@Slf4j
@RestController
@RequestMapping("/api/v1/gateway/account")
@RequiredArgsConstructor
public class AccountAssetsController {
    private static final long SUMMARY_QUERY_TIMEOUT_MS = 3_000L;
    private static final ExecutorService SUMMARY_EXECUTOR =
            Executors.newVirtualThreadPerTaskExecutor();
    private final GatewayProductSelection selection;
    private final GatewayProductServices products;

    public record ProductLineBalanceSummary(
            ProductLine productLine, boolean enabled, BalanceQueryResponse balances) {}

    @GetMapping("/summary")
    public ResponseEntity<Map<ProductLine, ProductLineBalanceSummary>> summary(
            @OperatingUser long owner, @RequestParam long userId) {
        if (userId <= 0)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "userId must be positive");
        if (owner != userId)
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "userId does not match authenticated user");
        var disabled = products.disabled();
        Map<ProductLine, CompletableFuture<ProductLineBalanceSummary>> futures =
                new EnumMap<>(ProductLine.class);
        for (ProductLine line : ProductLine.values()) {
            if (disabled.contains(line)) {
                futures.put(
                        line,
                        CompletableFuture.completedFuture(
                                new ProductLineBalanceSummary(
                                        line, false, new BalanceQueryResponse(0, List.of()))));
                continue;
            }
            futures.put(
                    line,
                    CompletableFuture.supplyAsync(
                                    () -> {
                                        var response =
                                                products.service(line, AccountService.class)
                                                        .balances(userId);
                                        return new ProductLineBalanceSummary(line, true, response);
                                    },
                                    SUMMARY_EXECUTOR)
                            .completeOnTimeout(
                                    new ProductLineBalanceSummary(
                                            line, true, new BalanceQueryResponse(0, List.of())),
                                    SUMMARY_QUERY_TIMEOUT_MS,
                                    TimeUnit.MILLISECONDS)
                            .exceptionally(
                                    ex -> {
                                        log.warn(
                                                "Asset summary query failed for productLine={},"
                                                        + " userId={}: {}",
                                                line,
                                                userId,
                                                ex.getMessage());
                                        return new ProductLineBalanceSummary(
                                                line, true, new BalanceQueryResponse(0, List.of()));
                                    }));
        }
        CompletableFuture.allOf(futures.values().toArray(CompletableFuture[]::new)).join();
        Map<ProductLine, ProductLineBalanceSummary> result = new EnumMap<>(ProductLine.class);
        Arrays.stream(ProductLine.values())
                .forEach(line -> result.put(line, futures.get(line).join()));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @GetMapping("/balances")
    public ResponseEntity<BalanceQueryResponse> balances(
            @OperatingUser long owner, @RequestParam long userId, HttpServletRequest request) {
        ProductLine product = product(owner, userId, request);
        var balance =
                products.disabled().contains(product)
                        ? new BalanceQueryResponse(0, List.of())
                        : products.service(product, AccountService.class).balances(userId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(balance);
    }

    @GetMapping("/product-balances")
    public ResponseEntity<ProductBalanceQueryResponse> productBalances(
            @OperatingUser long owner,
            @RequestParam long userId,
            @RequestParam AccountType accountType,
            HttpServletRequest request) {
        ProductLine product = product(owner, userId, request);
        if (accountType.productLine().orElse(null) != product)
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "account type does not match product");
        var balance =
                products.disabled().contains(product)
                        ? new ProductBalanceQueryResponse(0, List.of())
                        : products.service(product, AccountService.class)
                                .productBalances(userId, accountType);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(balance);
    }

    private ProductLine product(long owner, long userId, HttpServletRequest request) {
        if (userId <= 0)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "userId must be positive");
        if (owner != userId)
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "userId does not match authenticated user");
        ProductLine product = selection.resolve(request, null, false);
        if (product == null)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "productLine is required");
        return product;
    }
}
