package com.surprising.gateway.provider.config;

import com.surprising.gateway.provider.auth.model.*;
import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.service.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.MethodParameter;
import org.springframework.http.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.server.ResponseStatusException;

public final class CurrentUserArgumentResolver implements HandlerMethodArgumentResolver {
    private final Supplier<AuthService> authServiceSupplier;

    public CurrentUserArgumentResolver(ObjectProvider<AuthService> provider) {
        this.authServiceSupplier = provider == null ? () -> null : provider::getIfAvailable;
    }

    public CurrentUserArgumentResolver(AuthService authService) {
        this.authServiceSupplier = () -> authService;
    }

    @Override
    public boolean supportsParameter(MethodParameter p) {
        if (!p.hasParameterAnnotation(CurrentUser.class)
                && !p.hasParameterAnnotation(OperatingUser.class)) return false;
        Class<?> type = p.getParameterType();
        return type == long.class || type == Long.class || type == JwtPrincipal.class;
    }

    @Override
    public Object resolveArgument(
            MethodParameter p,
            ModelAndViewContainer mav,
            NativeWebRequest req,
            WebDataBinderFactory binder) {
        JwtPrincipal principal = resolvePrincipal(req.getNativeRequest(HttpServletRequest.class));
        if (p.getParameterType() == JwtPrincipal.class) return principal;
        return p.hasParameterAnnotation(OperatingUser.class)
                ? principal.operatingUserId()
                : principal.userId();
    }

    private JwtPrincipal resolvePrincipal(HttpServletRequest request) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof JwtPrincipal p)
            return p;
        AuthService authService = authServiceSupplier.get();
        if (authService == null || request == null)
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "unauthenticated");
        try {
            JwtPrincipal principal =
                    authService.authenticateBearer(request.getHeader(HttpHeaders.AUTHORIZATION));
            if (principal == null)
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "unauthenticated");
            return principal;
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, ex.getMessage());
        } catch (IllegalStateException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        }
    }
}
