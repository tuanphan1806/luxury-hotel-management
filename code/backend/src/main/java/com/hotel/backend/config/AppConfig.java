package com.hotel.backend.config;


import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import com.hotel.backend.service.UserServiceDetail;

import lombok.RequiredArgsConstructor;

import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import static org.springframework.security.config.http.SessionCreationPolicy.STATELESS;

import org.springframework.core.annotation.Order;
import org.springframework.security.config.Customizer;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
@Configuration(proxyBeanMethods = false)
@RequiredArgsConstructor
@EnableMethodSecurity
public class AppConfig {
    //khoi tao spring web security
    //config spring web configurer
    //khoi tao bean cho password encoder
    private final CustomizeRequestFilter requestFilter;
    private final UserServiceDetail userServiceDetail;
    private final CustomAuthenticationEntryPoint authenticationEntryPoint;
//     .authorizeHttpRequests(request -> request
//     // Public endpoints
//     .requestMatchers(HttpMethod.POST, "/api/user/add").permitAll()
//     .requestMatchers(HttpMethod.POST, "/api/auth/login").permitAll()
//     .requestMatchers("/uploads/**").permitAll()

//     // Admin only
//     .requestMatchers("/api/admin/**").hasRole("ADMIN")

//     // Còn lại phải đăng nhập
//     .anyRequest().authenticated()
// )

    @Bean
    @Order(2)
public SecurityFilterChain securityFilterChain(
        HttpSecurity http,
        AuthenticationManager authenticationManager
) throws Exception {
    // API authentication is carried by an Authorization bearer token, not an
    // ambient session cookie. The only credential cookie is the HttpOnly
    // refresh token; production keeps it Secure + SameSite=Lax and the browser
    // reaches this service through the same-origin /backend_proxy. Keep this
    // threat-model comment with the intentional stateless CSRF decision.
    http.cors(Customizer.withDefaults())
        .csrf(AbstractHttpConfigurer::disable)
        .authorizeHttpRequests(request -> request
       
            .requestMatchers(HttpMethod.POST, "/auth/logout").authenticated()
            .requestMatchers("/auth/**").permitAll()
            .requestMatchers("/actuator/health", "/actuator/health/readiness", "/actuator/info", "/v3/**", "/swagger-ui*/*swagger-initializer*", "/swagger-ui*/**", "/favicon.ico").permitAll()
            .requestMatchers("/actuator/**").hasRole("ADMIN")
            .requestMatchers("/uploads/refund_proofs/**").denyAll()
            .requestMatchers(HttpMethod.GET, "/api/refund-proofs/{id}").permitAll()
            .requestMatchers(HttpMethod.GET, "/uploads/**").permitAll()
            .requestMatchers(HttpMethod.GET, "/facilities/**", "/room_types/**", "/galeries/**",
                    "/avatar/**", "/add_on_services/**").permitAll()
            .requestMatchers(HttpMethod.POST, "/api/chat").permitAll()
            .requestMatchers(HttpMethod.POST, "/api/contact-messages").permitAll()
            .requestMatchers(HttpMethod.POST, "/api/payments/sepay/webhook").permitAll()
            .requestMatchers(HttpMethod.POST, "/api/email/brevo/webhook").permitAll()
            .requestMatchers(HttpMethod.GET, "/api/payments/result/*").permitAll()
            .requestMatchers(HttpMethod.POST, "/api/payments/result/*/abandon").permitAll()
            .requestMatchers(HttpMethod.POST, "/api/payments/cash").hasAnyRole("ADMIN", "STAFF")
            .requestMatchers(HttpMethod.POST, "/api/payments/refund").hasAnyRole("ADMIN", "STAFF")
            .requestMatchers(HttpMethod.GET, "/api/payments/refunds/{id}/recipient").permitAll()
            .requestMatchers(HttpMethod.PUT, "/api/payments/refunds/{id}/recipient").permitAll()
            .requestMatchers(HttpMethod.GET, "/api/payments/**").authenticated()
            .requestMatchers(HttpMethod.POST, "/api/payments/create").permitAll()
            .requestMatchers(CustomizeRequestFilter.PUBLIC_ROOM_TYPE_READS).permitAll()
            .requestMatchers(HttpMethod.GET, "/api/facilities/**").permitAll()
            .requestMatchers(HttpMethod.GET, "/api/galleries/**").permitAll()
            .requestMatchers(HttpMethod.GET, "/api/add-on-services/**").permitAll()
            .requestMatchers(HttpMethod.GET, "/api/reservations/*/services").permitAll()
            .requestMatchers(HttpMethod.POST, "/api/reservations/*/services").permitAll()
            // Chỉ review theo loại phòng là public. /api/reviews/my phải đi
            // qua authentication để frontend có thể refresh access token khi reload.
            .requestMatchers(HttpMethod.GET, "/api/reviews/room-type/**").permitAll()
            .requestMatchers(HttpMethod.GET, "/api/rooms/available").permitAll()
            .requestMatchers(HttpMethod.GET, "/api/reservations/availability").permitAll()
            .requestMatchers(HttpMethod.GET, "/api/booking-notices/{id}").permitAll()
            .requestMatchers(HttpMethod.PUT, "/api/booking-notices/{id}").permitAll()
            .requestMatchers(HttpMethod.POST, "/api/reservations/lookup").permitAll()
            .requestMatchers(HttpMethod.POST, "/api/pricing/quote").permitAll()
            // Đặt rule /my trước /{id}; nếu không "my" có thể bị xem như
            // path variable public và trả 403 từ method security thay vì 401 để refresh.
            .requestMatchers(HttpMethod.GET, "/api/reservations/my").authenticated()
            .requestMatchers(HttpMethod.GET, "/api/reservations/{id}").permitAll()
            .requestMatchers(HttpMethod.POST, "/api/reservations").permitAll()
            .requestMatchers(HttpMethod.PATCH, "/api/reservations/cancel/{id}").permitAll()
            .requestMatchers(HttpMethod.GET, "/api/reservations/{id}/refund-recipient").permitAll()
            .requestMatchers(HttpMethod.PUT, "/api/reservations/{id}/refund-recipient").permitAll()

            // .requestMatchers(HttpMethod.PATCH, "/api/user/change-password").permitAll()
            // .requestMatchers(HttpMethod.PATCH,"/api/reservations").permitAll()
            // .requestMatchers("/api/payments/**").permitAll()
            .anyRequest().authenticated())
        .sessionManagement(manager -> manager.sessionCreationPolicy(STATELESS))
        .authenticationManager(authenticationManager)
        .addFilterBefore(requestFilter, UsernamePasswordAuthenticationFilter.class)
        .exceptionHandling(ex -> ex
            .authenticationEntryPoint(authenticationEntryPoint)
            // .accessDeniedHandler((req, res, e) -> {
            //     res.setStatus(HttpServletResponse.SC_FORBIDDEN);
            //     res.setContentType("application/json");
            //     res.setCharacterEncoding("UTF-8");
            //     res.getWriter().write("""
            //         {"status": 403, "error": "Forbidden", "message": "%s"}
            //         """.formatted(e.getMessage()));
            // })
        );
    return http.build();
}

    @Bean
    public AuthenticationManager authenticationManager(PasswordEncoder passwordEncoder) {
        DaoAuthenticationProvider authProvider = new DaoAuthenticationProvider(userServiceDetail);
        authProvider.setPasswordEncoder(passwordEncoder);
        return new ProviderManager(authProvider);
    }


    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
