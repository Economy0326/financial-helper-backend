package com.financialhelper.account;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
class AccountIdentityMigrationIntegrationTest {
    @Autowired private DataSource dataSource;

    @Test
    void refusesCrossOwnerKeysThenPreservesPrimaryAliasAndLegacyOwner() {
        String schema = "identity_" + UUID.randomUUID().toString().replace("-", "");
        var flyway = Flyway.configure().locations("classpath:db/historical-versions").dataSource(dataSource).schemas(schema).defaultSchema(schema);
        var jdbc = new JdbcTemplate(dataSource);
        UUID owner = UUID.randomUUID();
        UUID legacy = UUID.randomUUID();
        UUID alias = UUID.randomUUID();
        try {
            flyway.target("77").load().migrate();
            jdbc.update("""
                    INSERT INTO %s.account(id, provider, provider_subject, status, created_at, updated_at)
                    VALUES (?, 'KAKAO', 'owner', 'ACTIVE', now(), now()),
                           (?, 'NAVER', 'legacy', 'ACTIVE', now(), now())
                    """.formatted(schema), owner, legacy);
            jdbc.update("""
                    INSERT INTO %s.account_identity(id, account_id, provider, provider_subject, created_at, last_seen_at)
                    VALUES (gen_random_uuid(), ?, 'KAKAO', 'owner', now(), now()),
                           (?, ?, 'NAVER', 'legacy', now(), now())
                    """.formatted(schema), owner, alias, owner);

            var candidate = flyway.target("78").load();
            assertThatThrownBy(candidate::migrate).isInstanceOf(FlywayException.class)
                    .hasStackTraceContaining("Login key belongs to another account");
            assertThat(candidate.info().current().getVersion().toString()).isEqualTo("77");
            jdbc.update("UPDATE " + schema + ".account_identity SET provider_subject='alias' WHERE id=?", alias);
            candidate.migrate();
            candidate.validate();

            assertThat(jdbc.queryForList("SELECT account_id FROM " + schema +
                    ".account_identity WHERE primary_login", UUID.class)).containsExactlyInAnyOrder(owner, legacy);
            assertThat(jdbc.queryForObject("SELECT primary_login FROM " + schema +
                    ".account_identity WHERE id=? AND account_id=?", Boolean.class, alias, owner)).isFalse();
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM information_schema.columns
                    WHERE table_schema=? AND table_name='account' AND column_name IN ('provider','provider_subject')
                    """, Integer.class, schema)).isZero();
        } finally {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }
}
