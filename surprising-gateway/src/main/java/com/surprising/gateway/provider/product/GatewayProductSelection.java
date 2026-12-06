package com.surprising.gateway.provider.product;

import com.surprising.gateway.provider.exception.GatewayExceptions.ProductUnavailableException;
import com.surprising.gateway.provider.support.CachedRequestBody;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.*;

/** 解析请求的产品归属；任何来源冲突都拒绝，不能用头覆盖正文或批量请求中的其他产品。 */
@Component
public final class GatewayProductSelection {
    public static final String RESOLVED_PRODUCT =
            GatewayProductSelection.class.getName() + ".product";
    private static final String RESOLVED_BODY = GatewayProductSelection.class.getName() + ".body";
    private static final List<String> HEADER_SELECTORS =
            List.of("X-Product-Line", "X-Account-Type", "X-Contract-Type");
    private static final List<String> SELECTORS =
            List.of(
                    "productLine",
                    "product-line",
                    "product_line",
                    "accountType",
                    "account-type",
                    "account_type",
                    "contractType",
                    "contract-type",
                    "contract_type");
    private final GatewayProductServices products;
    private final ObjectMapper mapper;

    public GatewayProductSelection(GatewayProductServices products, ObjectMapper mapper) {
        this.products = products;
        this.mapper = mapper;
    }

    public ProductLine resolve(HttpServletRequest request, byte[] body, boolean productRequired) {
        if (request != null
                && request.getAttribute(RESOLVED_PRODUCT) instanceof ProductLine cached
                && request.getAttribute(RESOLVED_BODY) == body) {
            if (productRequired) requireEnabled(cached);
            return cached;
        }
        Set<ProductLine> selected = EnumSet.noneOf(ProductLine.class);
        for (String name : HEADER_SELECTORS) {
            var headers = request.getHeaders(name);
            if (headers != null)
                while (headers.hasMoreElements()) add(selected, headers.nextElement());
        }
        for (String name : SELECTORS) {
            String[] values = request.getParameterValues(name);
            if (values != null) for (String value : values) add(selected, value);
        }
        String path = request.getRequestURI();
        if (path.equals("/api/v3") || path.startsWith("/api/v3/")) selected.add(ProductLine.SPOT);
        if (path.startsWith("/fapi/")) selected.add(ProductLine.LINEAR_PERPETUAL);
        if (path.startsWith("/dapi/")) selected.add(ProductLine.INVERSE_PERPETUAL);
        if (path.startsWith("/eapi/")) selected.add(ProductLine.OPTION);
        if (body != null && body.length != 0) {
            try {
                collect(selected, CachedRequestBody.requestTree(request, body, mapper));
            } catch (tools.jackson.core.JacksonException ex) {
                throw badRequest("invalid JSON body");
            }
        }
        if (selected.size() > 1) throw badRequest("conflicting product selectors");
        ProductLine product = selected.stream().findFirst().orElse(null);
        if (product == null && productRequired) {
            if (products.enabled().size() != 1)
                throw badRequest("productLine is required for a multi-product Gateway");
            product = products.enabled().getFirst();
        }
        if (product != null && productRequired) {
            requireEnabled(product);
        }
        if (product != null && request != null) {
            request.setAttribute(RESOLVED_PRODUCT, product);
            request.setAttribute(RESOLVED_BODY, body);
        }
        return product;
    }

    private void requireEnabled(ProductLine product) {
        try {
            products.requireEnabled(product);
        } catch (ProductUnavailableException unavailable) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND, unavailable.getMessage(), unavailable);
        }
    }

    private void collect(Set<ProductLine> selected, JsonNode node) {
        if (node == null) return;
        if (node.isObject())
            for (String name : SELECTORS) {
                JsonNode value = node.get(name);
                if (value != null && !value.isNull()) {
                    if (!value.isString()) throw badRequest("product selector must be a string");
                    add(selected, value.asText());
                }
            }
        if (node.isObject() || node.isArray()) for (JsonNode child : node) collect(selected, child);
    }

    private void add(Set<ProductLine> selected, String value) {
        if (Guards.isBlank(value)) return;
        if ("FUNDING".equalsIgnoreCase(value)) {
            selected.add(ProductLine.SPOT);
            return;
        }
        selected.add(
                ProductLine.fromExternalCode(value)
                        .orElseThrow(() -> badRequest("unsupported product line: " + value)));
    }

    private ResponseStatusException badRequest(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }
}
