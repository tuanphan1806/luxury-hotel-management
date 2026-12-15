package com.hotel.backend.config;

import com.hotel.backend.entity.User;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.exception.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class DeskOperatorConfig implements WebMvcConfigurer {
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // Check the original tab's operator before any actor-scoped idempotency lookup.
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                String expected = request.getHeader("X-Desk-Operator");
                if (expected == null) return true;
                var authentication = SecurityContextHolder.getContext().getAuthentication();
                if (authentication == null || !(authentication.getPrincipal() instanceof User actor)
                        || !expected.equals(actor.getType().name() + ":" + actor.getId())) {
                    throw new AppException(ErrorCode.DESK_OPERATOR_CHANGED);
                }
                return true;
            }
        }).addPathPatterns("/api/payments/create", "/api/payments/cash", "/api/payments/refund/*/cash-complete",
                "/api/reservation-operations/refunds/*/begin-cash", "/api/reservation-operations/refunds/*/release-cash");
    }
}
