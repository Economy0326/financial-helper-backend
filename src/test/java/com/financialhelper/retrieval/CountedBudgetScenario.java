package com.financialhelper.retrieval;

import com.financialhelper.account.AccountSessionService;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Use a fresh disposable cluster. Only the candidate's reservation prices are substituted. */
public final class CountedBudgetScenario {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final JsonMapper json = JsonMapper.builder().build();

    private CountedBudgetScenario(DriverManagerDataSource source) {
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    }

    public static void main(String[] args) throws Exception {
        DocumentHybridScenario.verifyIsolation();
        var source = new DriverManagerDataSource(System.getenv("SPRING_DATASOURCE_URL"),
                System.getenv("SPRING_DATASOURCE_USERNAME"), System.getenv("SPRING_DATASOURCE_PASSWORD"));
        var scenario = new CountedBudgetScenario(source);
        var migrations = Flyway.configure().dataSource(source).load();
        if (List.of(args).equals(List.of("--write"))) {
            assertThat(migrations.info().current()).isNull();
            migrations.migrate();
            scenario.checkBudgets();
            System.out.println("Verified admission, dispatch, settlement and unknown reservations");
        } else if (List.of(args).equals(List.of("--recover"))) {
            migrations.validate();
            scenario.recover();
            System.out.println("Verified fallback, read and idempotent save in a second JVM");
        } else throw new IllegalArgumentException("Unknown fixture phase");
    }

    private void checkBudgets() {
        var chatPrices = new GuidancePricing(GuidancePricing.GENERATOR);
        var countedPrices = mock(GuidancePricing.class);
        for (int slot = 1; slot <= 4; slot++) {
            var normal = chatPrices.slot(slot);
            var capped = spy(normal);
            long reserve = normal.cost(18_000, 0, normal.outputLimit());
            doReturn(reserve).when(capped).reserve();
            doReturn(reserve).when(capped).previousReserve();
            when(countedPrices.slot(slot)).thenReturn(capped);
        }
        var chat = new GuidanceBudget(db, chatPrices);
        var counted = new GuidanceBudget(db, countedPrices);
        var old = new Session();
        var next = new Session();
        policy(20_000_000_000L, 20_000_000_000L);
        admit(chat, old);
        assertThat(held(old)).isEqualTo(11_141_000_000L);
        assertThatThrownBy(() -> dispatch(counted, old, 1)).isInstanceOf(GuidanceApiException.class);
        policy(200_000_000L, 1_000_000_000L);
        assertThatThrownBy(() -> admit(counted, next)).isInstanceOf(GuidanceApiException.class);
        assertThat(held(old)).isEqualTo(11_141_000_000L);
        assertThat(value("select count(*) from document_guidance_session where id=?", next.id)).isZero();

        var legacy = dispatch(chat, old, 1);
        var confirmed = new RagChatTransport.Observation();
        confirmed.attempted = true;
        confirmed.usage = new RagChatTransport.Completion(null, 100, 20, 20);
        tx.executeWithoutResult(s -> chat.finish(legacy, confirmed));
        close(old);
        admit(counted, next);
        assertThat(held(next)).isEqualTo(154_200_000L);
        assertThatThrownBy(() -> dispatch(chat, next, 1)).isInstanceOf(GuidanceApiException.class);
        var first = dispatch(counted, next, 1);
        tx.executeWithoutResult(s -> counted.finish(first, confirmed));
        var unidentified = dispatch(counted, next, 2);
        // The previous writer vanishes after committing its send permission. No finish receipt exists.
        var fresh = new GuidanceBudget(db, countedPrices);
        assertThatThrownBy(() -> dispatch(fresh, next, 2)).isInstanceOf(GuidanceApiException.class);
        assertThat(value("select coalesce(cost_nano_usd,reserved_nano_usd) from guidance_call_budget where id=?",
                unidentified.id())).isEqualTo(17_100_000L);
        var unknown = new RagChatTransport.Observation();
        unknown.attempted = true;
        tx.executeWithoutResult(s -> {
            fresh.finish(unidentified, unknown);
            fresh.finish(unidentified, confirmed);
            fresh.finish(first, new RagChatTransport.Observation());
        });
        close(next);
        assertThat(held(next)).isZero();
        assertThat(value("select count(*) from guidance_call_budget where id=? and finished_at is not null and cost_nano_usd is null",
                unidentified.id())).isOne();
        assertThat(value("select cost_nano_usd from guidance_call_budget where id=?", first.id())).isEqualTo(505_000L);
        assertThat(value("select cost_nano_usd from guidance_call_budget where id=?", legacy.id())).isEqualTo(505_000L);
        assertThat(value("select count(*) from document_guidance_session where account_id=? and daily_slot=1", next.owner)).isOne();
        policy(160_000_000L, 1_000_000_000L);
        assertThatThrownBy(() -> admit(fresh, new Session())).isInstanceOf(GuidanceApiException.class);
        // Leave a real committed follow-up dispatch without a receipt for the next JVM.
        policy(200_000_000L, 1_000_000_000L);
        var pending = new Session();
        admit(counted, pending);
        var guide = new FinancialGuidance.Guide(DocumentRagService.Status.INSUFFICIENT, List.of(), List.of());
        for (int slot : List.of(1, 2)) {
            var call = dispatch(counted, pending, slot);
            tx.executeWithoutResult(s -> counted.finish(call, confirmed));
        }
        var selected = new FinancialGuidance.Option(UUID.randomUUID(), "첫 항목");
        var question = new FinancialGuidance.Question(UUID.randomUUID(), "어느 항목을 확인할까요?",
                List.of(selected, new FinancialGuidance.Option(UUID.randomUUID(), "둘째 항목")));
        var firstGuide = new GuidanceTurn.Verified(new FinancialGuidance.Draft(guide, List.of(question)), List.of());
        var choices = List.of(new GuidanceSessions.Choice(question.id(), selected.id()));
        db.update("""
                update document_guidance_session set question='fixture',state='FOLLOWUP',verified=?::jsonb,
                  submitted=?::jsonb where id=?
                """, json.writeValueAsString(firstGuide), json.writeValueAsString(choices), pending.id);
        dispatch(counted, pending, 3);
        db.update("update document_guidance_session set processing_until=clock_timestamp() where id=?", pending.id);
        policy(0, 0);
    }

    private void recover() {
        var id = db.queryForObject("select id from document_guidance_session where state='FOLLOWUP'", UUID.class);
        var owner = db.queryForObject("select account_id from document_guidance_session where id=?", UUID.class, id);
        var key = db.queryForObject("select start_key from document_guidance_session where id=?", UUID.class, id);
        var accounts = mock(AccountSessionService.class);
        when(accounts.currentAccountId()).thenReturn(Optional.of(owner));
        var catalog = new PublicDocumentCatalog(db, null, null, null, null);
        var sessions = new GuidanceSessions(db, tx.getTransactionManager(), accounts, Optional.empty(),
                catalog, json, null, null, null, Duration.ofSeconds(90));
        var view = sessions.byStartKey(key);
        assertThat(view.state()).isEqualTo(GuidanceSessions.State.FALLBACK);
        assertThat(sessions.view(id)).isEqualTo(view);
        var reports = new SavedGuidanceReports(db, accounts, json, catalog);
        for (int i=0; i<2; i++) {
            UUID saved = tx.execute(s -> reports.save(id));
            assertThat(saved).isEqualTo(id);
        }
        assertThat(reports.list(0)).hasSize(1);
        assertThat(reports.read(id).guide()).isEqualTo(view.guide());
        tx.executeWithoutResult(s -> reports.delete(id));
        assertThat(reports.list(0)).isEmpty();
        assertThat(value("select count(*) from document_guidance_session where account_id=? and daily_slot=1",owner)).isOne();
        assertThat(value("select count(sent_at) from guidance_call_budget where session_id=?",id)).isEqualTo(3L);
        assertThat(value("select reserved_nano_usd from guidance_call_budget where session_id=? and slot=3 and cost_nano_usd is null and finished_at is null",id))
                .isEqualTo(57_000_000L);
    }

    private record Session(UUID id, UUID owner, UUID attempt) {
        Session() { this(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()); }
    }

    private void admit(GuidanceBudget budget, Session session) {
        tx.executeWithoutResult(s -> {
            db.update("insert into account(id,status,created_at,updated_at) values(?,'ACTIVE',now(),now())",session.owner);
            db.update("""
                    insert into document_guidance_session(id,account_id,start_key,state,attempt,processing_until,
                      charge_day,daily_slot,expires_at,retain_until) values(?,?,gen_random_uuid(),'INITIAL',?,
                      now()+interval '2 minutes',current_date,1,now()+interval '1 hour',now()+interval '2 hours')
                    """, session.id, session.owner, session.attempt);
            budget.admit(session.id, true);
        });
    }

    private GuidanceBudget.Dispatch dispatch(GuidanceBudget budget, Session session, int slot) {
        return tx.execute(s -> budget.dispatch(session.id, session.attempt, slot));
    }
    private void close(Session session) {
        db.update("update document_guidance_session set state='FAILED',attempt=null,processing_until=null where id=?",session.id);
    }
    private long held(Session session) {
        return value("select coalesce(sum(reserved_nano_usd),0) from guidance_reserved_call where session_id=?", session.id);
    }
    private long value(String sql, Object argument) {
        return db.queryForObject(sql, Long.class, argument);
    }
    private void policy(long day, long month) {
        db.update("update guidance_budget_policy set daily_nano_usd=?,monthly_nano_usd=?,concurrent_turns=2 where singleton", day, month);
    }
}
