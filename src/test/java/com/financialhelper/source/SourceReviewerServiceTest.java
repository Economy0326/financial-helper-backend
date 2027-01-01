package com.financialhelper.source;

import com.financialhelper.account.AccountPrincipal;
import com.financialhelper.account.AccountProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SourceReviewerServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final SourceReviewerService service = new SourceReviewerService(jdbc);

    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    @Test void unauthenticatedRequestCannotReview() {
        assertThatThrownBy(service::requireReviewer).isInstanceOfSatisfying(SourceReviewException.class,
                exception -> assertThat(exception.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED));
        verifyNoInteractions(jdbc);
    }

    @Test void authenticatedAccountWithoutExplicitGrantCannotReview() {
        authenticated();
        assertThatThrownBy(service::requireReviewer).isInstanceOfSatisfying(SourceReviewException.class,
                exception -> assertThat(exception.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
    }

    @Test void activeReviewerUsesAuthenticatedAccountId() {
        UUID id = authenticated();
        when(jdbc.queryForObject(anyString(), eq(Boolean.class), eq(id))).thenReturn(true);
        assertThat(service.requireReviewer()).isEqualTo(id);
    }

    private UUID authenticated() {
        var principal = new AccountPrincipal(UUID.randomUUID(), AccountProvider.KAKAO, "synthetic-reviewer-test");
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
        return principal.accountId();
    }
}
