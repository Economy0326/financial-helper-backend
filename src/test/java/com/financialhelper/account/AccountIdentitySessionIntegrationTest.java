package com.financialhelper.account;

import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class AccountIdentitySessionIntegrationTest {
    @Autowired private AccountSessionService sessions;
    @Autowired private EntityManager entities;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void secondaryLoginAndExistingSessionsUseThePrimaryUntilItIsUnavailable() {
        String subject = UUID.randomUUID().toString();
        var primary = sessions.createSession(AccountProvider.KAKAO, subject, "fixture");
        UUID owner = primary.account().getId();
        entities.flush();
        jdbc.update("""
                INSERT INTO account_identity(id, account_id, provider, provider_subject, created_at, last_seen_at)
                VALUES (gen_random_uuid(), ?, 'NAVER', ?, now(), now())
                """, owner, subject);

        var secondary = sessions.createSession(AccountProvider.NAVER, subject, "fixture");
        assertThat(secondary.account().getId()).isEqualTo(owner);
        var expected = new AccountPrincipal(owner, AccountProvider.KAKAO, subject);
        assertThat(sessions.resolve(secondary.rawToken())).contains(expected);
        assertThat(sessions.resolve(primary.rawToken())).contains(expected);

        entities.flush();
        jdbc.update("UPDATE account_identity SET primary_login=false WHERE account_id=? AND primary_login", owner);
        entities.clear();
        assertThat(sessions.resolve(primary.rawToken())).isEmpty();
        assertThat(sessions.resolve(secondary.rawToken())).isEmpty();
    }
}
