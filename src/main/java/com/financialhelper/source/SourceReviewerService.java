package com.financialhelper.source;

import com.financialhelper.account.AccountPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import java.util.UUID;

/** Checks the current account and its explicit source-review grant. */
@Service
public class SourceReviewerService {
    private final JdbcTemplate jdbc;

    public SourceReviewerService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public UUID requireReviewer() {
        return requireReviewer(jdbc);
    }

    static UUID requireReviewer(JdbcTemplate jdbc) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof AccountPrincipal principal)) {
            throw new SourceReviewException(HttpStatus.UNAUTHORIZED, "SOURCE_REVIEW_LOGIN_REQUIRED");
        }
        UUID accountId = principal.accountId();
        Boolean allowed = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM source_reviewer_grant g JOIN account a ON a.id = g.account_id
                    WHERE g.account_id = ? AND g.revoked_at IS NULL AND a.status = 'ACTIVE')
                """, Boolean.class, accountId);
        if (!Boolean.TRUE.equals(allowed)) {
            throw new SourceReviewException(HttpStatus.FORBIDDEN, "SOURCE_REVIEW_FORBIDDEN");
        }
        return accountId;
    }

    public enum Decision { APPROVE, REJECT }
}
