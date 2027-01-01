package com.financialhelper.account;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
public class AccountSessionAuthenticationFilter extends OncePerRequestFilter {

    // 의존성 주입
    private final AccountSessionService sessionService;
    private final AccountProperties properties;

    public AccountSessionAuthenticationFilter(AccountSessionService sessionService,
                                              AccountProperties properties) {
        this.sessionService = sessionService;
        this.properties = properties;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String token = cookie(request, properties.cookieName());
        if (token != null) {
            sessionService.resolve(token).ifPresent(principal -> {
                // 확인된 세션의 사용자로 현재 요청의 인증 객체를 생성한다.
                UsernamePasswordAuthenticationToken authentication =
                        // principal, credentials, authorities
                        UsernamePasswordAuthenticationToken.authenticated(principal, null, java.util.List.of());
                authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                SecurityContextHolder.getContext().setAuthentication(authentication);
            });
        }
        filterChain.doFilter(request, response);
    }

    private static String cookie(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return null;
        for (Cookie cookie : cookies) if (name.equals(cookie.getName())) return cookie.getValue();
        return null;
    }
}
