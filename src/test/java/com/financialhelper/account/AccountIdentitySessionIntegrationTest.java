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
    void expiredSessionCannotAuthenticateItsStillActiveNaverAccount() {
        var login = sessions.createSession(AccountProvider.NAVER, UUID.randomUUID().toString(), "fixture");
        entities.flush();
        assertThat(sessions.resolve(login.rawToken())).isPresent();
        assertThat(jdbc.update("""
                update account_session set created_at=now()-interval '13 hours',
                       expires_at=now()-interval '1 second' where account_id=?
                """, login.account().getId())).isEqualTo(1);
        entities.clear();
        assertThat(sessions.resolve(login.rawToken())).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from account_identity where account_id=?",
                Integer.class, login.account().getId())).isEqualTo(1);
    }

    @Test
    void disabledAccountCannotUseAnExistingSessionOrCreateAnother() {
        String subject = UUID.randomUUID().toString();
        var login = sessions.createSession(AccountProvider.NAVER, subject, "fixture");
        entities.flush();
        jdbc.update("update account set status='DISABLED' where id=?", login.account().getId());
        assertThat(sessions.resolve(login.rawToken())).isEmpty();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> sessions.createSession(AccountProvider.NAVER, subject, "fixture"))
                .isInstanceOf(AccountAuthenticationException.class);
        assertThat(jdbc.queryForObject("select count(*) from account_session where account_id=?",
                Integer.class, login.account().getId())).isEqualTo(1);
    }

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
