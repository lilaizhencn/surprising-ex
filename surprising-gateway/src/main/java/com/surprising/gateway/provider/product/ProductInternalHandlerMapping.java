package com.surprising.gateway.provider.product;

import com.surprising.gateway.provider.support.CachedRequestBody;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.handler.AbstractHandlerMapping;

/** 保留独立做市、价格和生命周期服务的内部 HTTP 契约，处理器来自选中产品线的业务容器。 */
@Component
public final class ProductInternalHandlerMapping extends AbstractHandlerMapping {
    private final GatewayProductServices products;
    private final GatewayProductSelection selection;

    public ProductInternalHandlerMapping(
            GatewayProductServices products, GatewayProductSelection selection) {
        this.products = products;
        this.selection = selection;
        setOrder(-1);
    }

    public static boolean isProductEndpoint(String path) {
        return path.startsWith("/api/v1/accounts/")
                || path.startsWith("/api/v1/admin/accounts/")
                || path.startsWith("/api/v1/trading/")
                || path.startsWith("/api/v1/admin/trading/")
                || path.equals("/api/v1/trading/orders")
                || path.equals("/api/v1/instruments/admin/order-settings")
                || path.startsWith("/internal/v1/accounts/")
                || path.startsWith("/internal/v1/trading/")
                || path.startsWith("/api/v1/price/index")
                || path.startsWith("/api/v1/price/mark")
                || path.startsWith("/api/v1/price/market-probe")
                || path.startsWith("/api/v1/candlestick")
                || path.startsWith("/api/v1/risk")
                || path.startsWith("/api/v1/admin/risk")
                || path.startsWith("/api/v1/liquidations")
                || path.startsWith("/api/v1/admin/liquidations")
                || path.startsWith("/api/v1/funding")
                || path.startsWith("/api/v1/insurance")
                || path.startsWith("/api/v1/adl");
    }

    @Override
    protected Object getHandlerInternal(HttpServletRequest request) throws Exception {
        if (!isProductEndpoint(request.getRequestURI())) return null;
        var product =
                selection.resolve(
                        request, (byte[]) request.getAttribute(CachedRequestBody.BODY), true);
        try {
            return products.internalMapping(product).getHandler(request);
        } catch (
                com.surprising.gateway.provider.exception.GatewayExceptions
                                .ProductUnavailableException
                        unavailable) {
            // Handler尚未选中，ControllerAdvice不能承担此处的HTTP异常转换。
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.NOT_FOUND,
                    unavailable.getMessage(),
                    unavailable);
        }
    }
}
