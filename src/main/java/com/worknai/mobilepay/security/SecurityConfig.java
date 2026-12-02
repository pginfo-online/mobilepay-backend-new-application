package com.worknai.mobilepay.security;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.config.MobilePayProperties;
import com.worknai.mobilepay.modules.admin.application.LocalStaffPasswords;
import com.worknai.mobilepay.modules.admin.application.StaffPrincipal.Role;
import com.worknai.mobilepay.modules.identity.application.IdentityService;
import com.worknai.mobilepay.modules.risk.application.RateLimits;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.HeadersConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration
class SecurityConfig {
    @Bean
    PasswordEncoder passwordEncoder() {
        return Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
    }

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    OpenAPI openApi() {
        return new OpenAPI().components(new Components().addSecuritySchemes("bearerAuth", new SecurityScheme()
                .type(SecurityScheme.Type.HTTP).scheme("bearer")))
                .addSecurityItem(new SecurityRequirement().addList("bearerAuth"));
    }

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    CorsConfigurationSource corsConfigurationSource(MobilePayProperties properties) {
        var source = new UrlBasedCorsConfigurationSource();
        List<String> origins = properties.cors().allowedOrigins();
        if (!origins.isEmpty()) {
            var config = new CorsConfiguration();
            config.setAllowedOrigins(origins);
            config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
            config.setAllowedHeaders(List.of("Authorization", "Content-Type", "Idempotency-Key"));
            config.setExposedHeaders(List.of("WWW-Authenticate"));
            config.setAllowCredentials(false);
            config.setMaxAge(3600L);
            source.registerCorsConfiguration("/api/**", config);
        }
        return source;
    }

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    SecurityFilterChain security(HttpSecurity http, IdentityService identity, RateLimits limits, StaffAuthentication staff,
                                 ObjectProvider<LocalStaffPasswords> localStaff, Environment env) throws Exception {
        var localPasswords = localStaff.getIfAvailable();
        return http.csrf(AbstractHttpConfigurer::disable)
                .cors(Customizer.withDefaults())
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable).logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(sessions -> sessions.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(headers -> headers
                        .frameOptions(HeadersConfigurer.FrameOptionsConfig::deny)
                        .referrerPolicy(referrer -> referrer.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER)))
                .authorizeHttpRequests(routes -> {
                    if (env.matchesProfiles("local | staging")) {
                        routes.requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll();
                    }
                    if (localPasswords != null) {
                        routes.requestMatchers(HttpMethod.POST, "/api/v1/admin/auth/login").permitAll()
                                .requestMatchers(HttpMethod.DELETE, "/api/v1/admin/auth/session").hasAuthority("STAFF_PASSWORD");
                    }
                    routes.requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**", "/actuator/prometheus").permitAll()
                            .requestMatchers(HttpMethod.GET, "/api/v1/public/gifts/*", "/api/v1/gifts/categories").permitAll()
                            .requestMatchers(HttpMethod.POST, "/api/v1/auth/register", "/api/v1/auth/login",
                                    "/api/v1/auth/otp/request", "/api/v1/auth/otp/verify",
                                    "/api/v1/auth/refresh", "/api/v1/auth/recovery", "/api/v1/auth/recovery/reset",
                                    "/webhooks/payonclick", "/webhooks/cashfree").permitAll()
                            .requestMatchers(HttpMethod.GET, "/api/v1/admin/me").hasAuthority("STAFF")
                            .requestMatchers(HttpMethod.GET, "/api/v1/admin/staff").hasAuthority(staffRole(Role.SECURITY_ADMIN))
                            .requestMatchers(HttpMethod.POST, "/api/v1/admin/staff").hasAuthority(staffRole(Role.SECURITY_ADMIN))
                            .requestMatchers(HttpMethod.PUT, "/api/v1/admin/staff/*").hasAuthority(staffRole(Role.SECURITY_ADMIN))
                            .requestMatchers(HttpMethod.GET, "/api/v1/admin/customers", "/api/v1/admin/customers/*",
                                    "/api/v1/admin/complaints", "/api/v1/admin/complaints/*", "/api/v1/admin/complaints/*/provider-status")
                                .hasAnyAuthority(staffRole(Role.SUPPORT), staffRole(Role.OPERATIONS))
                            .requestMatchers(HttpMethod.POST, "/api/v1/admin/customers/search")
                                .hasAnyAuthority(staffRole(Role.SUPPORT), staffRole(Role.OPERATIONS))
                            .requestMatchers(HttpMethod.PUT, "/api/v1/admin/complaints/*/review")
                                .hasAnyAuthority(staffRole(Role.SUPPORT), staffRole(Role.OPERATIONS))
                            .requestMatchers(HttpMethod.PUT, "/api/v1/admin/customers/*/order-restriction")
                                .hasAuthority(staffRole(Role.OPERATIONS))
                            .requestMatchers(HttpMethod.GET, "/api/v1/admin/payments", "/api/v1/admin/payments/*")
                                .hasAnyAuthority(staffRole(Role.SUPPORT), staffRole(Role.OPERATIONS),
                                        staffRole(Role.FINANCE), staffRole(Role.AUDITOR))
                            .requestMatchers(HttpMethod.GET, "/api/v1/admin/refunds", "/api/v1/admin/dashboard",
                                    "/api/v1/admin/reconciliation/issues", "/api/v1/admin/reconciliation/*/coverage")
                                .hasAnyAuthority(staffRole(Role.OPERATIONS), staffRole(Role.FINANCE), staffRole(Role.AUDITOR))
                            .requestMatchers(HttpMethod.GET, "/api/v1/admin/provider/balance", "/api/v1/admin/provider/transactions",
                                    "/api/v1/admin/disputes", "/api/v1/admin/disputes/*")
                                .hasAnyAuthority(staffRole(Role.OPERATIONS), staffRole(Role.FINANCE))
                            .requestMatchers(HttpMethod.GET, "/api/v1/admin/reports/ledger", "/api/v1/admin/reports/ledger.csv",
                                    "/api/v1/admin/payments/*/ledger",
                                    "/api/v1/admin/reconciliation/evidence")
                                .hasAnyAuthority(staffRole(Role.FINANCE), staffRole(Role.AUDITOR))
                            .requestMatchers(HttpMethod.POST, "/api/v1/admin/reconciliation/evidence")
                                .hasAuthority(staffRole(Role.FINANCE))
                            .requestMatchers(HttpMethod.POST, "/api/v1/admin/reconciliation/*/replay-read")
                                .hasAuthority(staffRole(Role.OPERATIONS))
                            .requestMatchers(HttpMethod.GET, "/api/v1/admin/audit")
                                .hasAnyAuthority(staffRole(Role.SECURITY_ADMIN), staffRole(Role.AUDITOR))
                            .requestMatchers("/api/v1/admin", "/api/v1/admin/**").denyAll()
                            .requestMatchers("/api/v1/**").authenticated().anyRequest().denyAll();
                })
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, error) -> {
                            response.setHeader("WWW-Authenticate", "Bearer");
                            problem(response, 401, "AUTHENTICATION_REQUIRED");
                        })
                        .accessDeniedHandler((request, response, error) -> problem(response, 403, "ACCESS_DENIED")))
                .addFilterBefore(new ApiFilter(identity, staff, localPasswords, limits), AnonymousAuthenticationFilter.class)
                .build();
    }

    private static String staffRole(Role role) {
        return "STAFF_" + role.name();
    }

    private static void problem(HttpServletResponse response, int status, String code) throws IOException {
        response.setStatus(status);
        response.setContentType("application/problem+json");
        response.getWriter().write("{\"status\":" + status + ",\"code\":\"" + code + "\"}");
    }

    private static final class ApiFilter extends OncePerRequestFilter {
        private static final int MAX_BODY = 65_536;
        private final IdentityService identity;
        private final StaffAuthentication staff;
        private final LocalStaffPasswords localPasswords;
        private final RateLimits limits;

        private ApiFilter(IdentityService identity, StaffAuthentication staff, LocalStaffPasswords localPasswords,
                          RateLimits limits) {
            this.identity = identity;
            this.staff = staff;
            this.localPasswords = localPasswords;
            this.limits = limits;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            String path = request.getServletPath();
            if (!path.startsWith("/api/") && !path.startsWith("/webhooks/")) {
                chain.doFilter(request, response);
                return;
            }
            try {
                if (path.startsWith("/api/")) {
                    limits.count("api-ip", request.getRemoteAddr(), 600, 60_000);
                    if (path.startsWith("/api/v1/auth/")) response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
                    if (path.equals("/api/v1/admin") || path.startsWith("/api/v1/admin/")) {
                        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
                        limits.count("api-staff-ip", request.getRemoteAddr(), 180, 60_000);
                        authenticateStaff(request);
                    } else {
                        authenticateCustomer(request);
                    }
                }
                HttpServletRequest sized = request;
                if (request.getMethod().equals("POST") || request.getMethod().equals("PATCH") || request.getMethod().equals("PUT")) {
                    if (request.getContentLengthLong() > MAX_BODY) {
                        problem(response, 413, "PAYLOAD_TOO_LARGE");
                        return;
                    }
                    byte[] bytes = request.getInputStream().readNBytes(MAX_BODY + 1);
                    if (bytes.length > MAX_BODY) {
                        problem(response, 413, "PAYLOAD_TOO_LARGE");
                        return;
                    }
                    sized = new BodyRequest(request, bytes);
                }
                chain.doFilter(sized, response);
            } catch (ApiException e) {
                if (e instanceof ApiException.Throttled limited) response.setHeader("Retry-After", Long.toString(limited.seconds()));
                problem(response, e.status().value(), e.getMessage());
            }
        }

        private void authenticateStaff(HttpServletRequest request) {
            String header = request.getHeader(HttpHeaders.AUTHORIZATION);
            if (header != null && header.regionMatches(true, 0, "Bearer ", 0, 7)) {
                String token = header.substring(7);
                boolean local = localPasswords != null && LocalStaffPasswords.isAccessToken(token);
                var match = local ? localPasswords.authenticate(token) : staff.authenticate(token);
                match.ifPresent(principal -> {
                    limits.count("api-staff", principal.id().toString(), 120, 60_000);
                    var staffAccess = new SimpleGrantedAuthority("STAFF");
                    var role = new SimpleGrantedAuthority(staffRole(principal.role()));
                    var authorities = local ? List.of(staffAccess, role, new SimpleGrantedAuthority("STAFF_PASSWORD"))
                            : List.of(staffAccess, role);
                    var authentication = UsernamePasswordAuthenticationToken.authenticated(principal, null, authorities);
                    SecurityContextHolder.getContext().setAuthentication(authentication);
                });
            }
        }

        private void authenticateCustomer(HttpServletRequest request) {
            String header = request.getHeader("Authorization");
            if (header != null && header.regionMatches(true, 0, "Bearer ", 0, 7)) {
                identity.authenticate(header.substring(7)).ifPresent(principal -> {
                    limits.count("api-customer", principal.id().toString(), 180, 60_000);
                    var authentication = UsernamePasswordAuthenticationToken.authenticated(principal, null,
                            List.of(new SimpleGrantedAuthority("ROLE_" + principal.role())));
                    SecurityContextHolder.getContext().setAuthentication(authentication);
                });
            }
        }
    }

    private static final class BodyRequest extends HttpServletRequestWrapper {
        private final byte[] bytes;

        private BodyRequest(HttpServletRequest request, byte[] bytes) {
            super(request);
            this.bytes = bytes;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream body = new ByteArrayInputStream(bytes);
            return new ServletInputStream() {
                @Override public boolean isFinished() { return body.available() == 0; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener listener) { throw new UnsupportedOperationException(); }
                @Override public int read() { return body.read(); }
                @Override public int read(byte[] bytes, int offset, int length) { return body.read(bytes, offset, length); }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }
    }
}
