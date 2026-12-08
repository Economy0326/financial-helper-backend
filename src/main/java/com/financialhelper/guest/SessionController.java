package com.financialhelper.guest;

import com.financialhelper.account.AccountSessionService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;

@RestController
@RequestMapping("/api/v1/session")
public class SessionController {

    private static final String CSRF_COOKIE_NAME = "XSRF-TOKEN";
    private static final String LEGACY_CSRF_COOKIE_PATH = "/api/v1";

    private final AccountSessionService accountSessionService;
    private final CsrfTokenRepository csrfTokenRepository;

    public SessionController(
            AccountSessionService accountSessionService,
            CsrfTokenRepository csrfTokenRepository
    ) {
        this.accountSessionService = accountSessionService;
        this.csrfTokenRepository = csrfTokenRepository;
    }

    @GetMapping
    public ResponseEntity<SessionResponse> getSession(
            HttpServletRequest request,
            HttpServletResponse servletResponse
    ) {
        // Security filter chain과 같은 repository를 통해 token을 materialize한다.
        // 비인증 및 인증 session bootstrap 요청 모두에 표준 Path=/ cookie를 기록한다.
        CsrfToken csrfToken = csrfTokenRepository
                .loadDeferredToken(request, servletResponse)
                .get();
        String csrfTokenValue = csrfToken.getToken();

        SessionResponse response = accountSessionService.currentPrimaryIdentity()
                .map(identity -> new SessionResponse(true, true, identity.getAccount().getId(), identity.getProvider().name()))
                .orElseGet(() -> new SessionResponse(true, false, null, null));

        servletResponse.addHeader(
                HttpHeaders.SET_COOKIE,
                ResponseCookie
                        .from(CSRF_COOKIE_NAME, "")
                        .path(LEGACY_CSRF_COOKIE_PATH)
                        .maxAge(Duration.ZERO)
                        .build()
                        .toString()
        );

        return ResponseEntity
                .ok()
                .header(
                        csrfToken.getHeaderName(),
                        csrfTokenValue
                )
                .body(response);
    }
}
