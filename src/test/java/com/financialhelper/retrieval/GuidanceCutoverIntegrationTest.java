package com.financialhelper.retrieval;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class GuidanceCutoverIntegrationTest {
    @Autowired DataSource source;

    @Test
    void preservesChargesAndSavedReportAndClosesOlderPayloads() {
        String schema="guidance_"+UUID.randomUUID().toString().replace("-","");
        var migrations=Flyway.configure().locations("classpath:db/historical-versions").dataSource(source).schemas(schema).defaultSchema(schema);
        var db=new JdbcTemplate(source);
        String table=schema+".document_guidance_session";
        UUID owner=UUID.randomUUID();
        try {
            migrations.target("78").load().migrate();
            db.update("insert into "+schema+".account(id,status,created_at,updated_at) values(?,'ACTIVE',now(),now())",owner);
            db.update("insert into "+table+"(id,account_id,start_key,charge_day,daily_slot,state,question,verified,expires_at,retain_until) "+
                    "select gen_random_uuid(),?,gen_random_uuid(),current_date,n,'READY','fixture','{}',now()+interval '1 hour',now()+interval '25 hours' from generate_series(1,2) n",owner);
            db.update("insert into "+schema+".saved_guidance_report(id,account_id,question,guide,basis) "+
                    "select id,account_id,question,'{}','[]' from "+table+" where daily_slot=1");
            db.update("insert into "+table+"(id,account_id,start_key,charge_day,daily_slot,state,attempt,processing_until,expires_at,retain_until) "+
                    "values(gen_random_uuid(),?,gen_random_uuid(),current_date,3,'INITIAL',gen_random_uuid(),now()+interval '1 minute',now(),now())",owner);
            var next=migrations.target("79").load();
            assertThatThrownBy(next::migrate).isInstanceOf(FlywayException.class).hasStackTraceContaining("Wait for admitted guidance turns");
            assertThat(next.info().current().getVersion().toString()).isEqualTo("78");
            db.update("update "+table+" set state='READY',attempt=null,processing_until=null,expires_at=now()+interval '2 hours',retain_until=now()+interval '26 hours',verified='{}' where daily_slot=3");
            next.migrate();
            next.validate();
            assertThat(db.queryForList("select state from "+table+" order by daily_slot",String.class)).containsExactly("EXPIRED","EXPIRED","READY");
            assertThat(db.queryForObject("select count(*) from "+table+" where retain_until=expires_at",Integer.class)).isEqualTo(3);
            assertThat(db.queryForObject("select count(*) from "+table+" where state='EXPIRED' and (question is not null or verified is not null)",Integer.class)).isZero();
            assertThat(db.queryForObject("select count(*) from "+schema+".saved_guidance_report where account_id=?",Integer.class,owner)).isOne();
            assertThatThrownBy(() -> db.update("update "+table+" set state='READY',verified='{}' where daily_slot=2"))
                    .hasStackTraceContaining("guidance_one_current_per_account");
            db.update("update "+table+" set state='CHOOSING' where daily_slot=3");
            var budget=migrations.target("80").load();
            assertThatThrownBy(budget::migrate).isInstanceOf(FlywayException.class)
                    .hasStackTraceContaining("Drain admitted guidance");
            db.update("update "+table+" set state='READY' where daily_slot=3");
            budget.migrate();
            budget.validate();
            assertThat(db.queryForObject("select count(*) from "+table,Integer.class)).isEqualTo(3);
            assertThat(db.queryForObject("select count(*) from "+schema+".saved_guidance_report",Integer.class)).isOne();
            assertThat(db.queryForObject("select daily_nano_usd+monthly_nano_usd+concurrent_turns from "+schema+".guidance_budget_policy",Long.class)).isZero();
        } finally {
            db.execute("drop schema if exists "+schema+" cascade");
        }
    }
}
