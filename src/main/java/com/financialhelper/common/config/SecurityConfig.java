package com.financialhelper.common.config;

import com.financialhelper.account.AccountSessionAuthenticationFilter;
import com.financialhelper.account.RateLimitFilter;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import org.springframework.http.HttpMethod;

import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web
        .builders.HttpSecurity;

import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf
        .CookieCsrfTokenRepository;
import org.springframework.security.web.csrf
        .CsrfTokenRequestAttributeHandler;

@Configuration
public class SecurityConfig {

    private static final Logger log =
            LoggerFactory.getLogger(SecurityConfig.class);

    // CSRF 토큰 설정 -> 요청 위조 방지
    @Bean
    public CookieCsrfTokenRepository csrfTokenRepository() {
        CookieCsrfTokenRepository repository =
                CookieCsrfTokenRepository.withHttpOnlyFalse();
        repository.setCookieName("XSRF-TOKEN");
        repository.setCookiePath("/");
        repository.setHeaderName("X-XSRF-TOKEN");
        return repository;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            AccountSessionAuthenticationFilter accountSessionAuthenticationFilter,
            RateLimitFilter rateLimitFilter,
            CookieCsrfTokenRepository csrfTokenRepository
    ) throws Exception {

        // browser client가 double-submit token을 읽어 X-XSRF-TOKEN에 담는다.
        // 인증 credential이 아니며 설정된 cookie/header contract를 위해 읽을 수 있어야 한다.
        CsrfTokenRequestAttributeHandler csrfRequestHandler =
                new CsrfTokenRequestAttributeHandler();
        csrfRequestHandler.setCsrfRequestAttributeName("_csrf");

        http
                .cors(Customizer.withDefaults())

                .csrf(csrf -> csrf
                        .csrfTokenRepository(
                                csrfTokenRepository
                        )
                        .csrfTokenRequestHandler(csrfRequestHandler)
                )

                .exceptionHandling(exceptions -> exceptions
                        .defaultAuthenticationEntryPointFor((request,response,failure) -> {
                            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                            response.setContentType("application/json;charset=UTF-8");
                            response.getWriter().write("{\"error\":{\"code\":\"GENERAL_CONSULTATION_LOGIN_REQUIRED\",\"message\":\"로그인이 필요합니다.\"}}");
                        }, request -> request.getServletPath().equals("/api/v1/guidance")
                                || request.getServletPath().startsWith("/api/v1/guidance/"))
                        .defaultAuthenticationEntryPointFor(new org.springframework.security.web.authentication.Http403ForbiddenEntryPoint(),
                                org.springframework.security.web.util.matcher.AnyRequestMatcher.INSTANCE)
                        .accessDeniedHandler((request, response, exception) -> {
                            if (exception instanceof CsrfException) {
                                log.warn(
                                        "CSRF rejected request method={} path={} headerPresent={} cookiePresent={} authenticated={}",
                                        request.getMethod(),
                                        request.getRequestURI(),
                                        request.getHeader("X-XSRF-TOKEN") != null,
                                        hasCookie(request, "XSRF-TOKEN"),
                                        request.getUserPrincipal() != null
                                );
                            }
                            response.sendError(HttpServletResponse.SC_FORBIDDEN);
                        })
                )

                // 자체 계정 세션 사용하니까 기본 HTTP 세션은 STATELESS로 설정
                .sessionManagement(session -> session
                        .sessionCreationPolicy(SessionCreationPolicy.STATELESS)
                )

                // 필터 실행 순서 지정
                .addFilterBefore(rateLimitFilter, AnonymousAuthenticationFilter.class)
                .addFilterBefore(accountSessionAuthenticationFilter, RateLimitFilter.class)

                // 위에서부터 순서대로 검사하고
                // 처음 일치하는 인가 규칙 적용
                .authorizeHttpRequests(authorize -> authorize

                    .requestMatchers(
                            "/health", "/health/readiness", "/ready"
                    )
                    .permitAll()

                    .requestMatchers("/api/v1/auth/**")
                    .permitAll()

                    .requestMatchers(HttpMethod.GET, "/api/v1/official-documents").permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/v1/official-documents/search").permitAll()
                    .requestMatchers("/api/v1/guidance", "/api/v1/guidance/**").authenticated()

                    .requestMatchers("/api/v1/source-review/managed-documents/**").authenticated()
                    .requestMatchers("/api/v1/source-review/**").denyAll()
                    .requestMatchers(
                            HttpMethod.GET,
                            "/api/v1/session"
                    )
                    .permitAll()

                    .requestMatchers("/api/v1/consultations", "/api/v1/consultations/**",
                            "/api/v1/emergency", "/api/v1/emergency/**")
                    .denyAll()

                    // 정의되지 않은 나머지 요청은 모두 차단
                    // 필요한 API만 명시적 허용 방법
                    .anyRequest()
                    .denyAll()
                );

        return http.build();
    }

    private static boolean hasCookie(
            HttpServletRequest request,
            String name
    ) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return false;
        }
        for (Cookie cookie : cookies) {
            if (name.equals(cookie.getName())) {
                return true;
            }
        }
        return false;
    }
}
