package com.financialhelper.retrieval;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
class GuidanceBudget {
    // Standard GPT-5.4 mini in nano-USD per token. Reserve its context ceiling rather
    // than inferring provider token counts from Korean characters or serialized bytes.
    static final long CALL_MAX = 400_000L * 750 + RagChatTransport.MAX_COMPLETION_TOKENS * 4500L;
    private final JdbcTemplate db;
    private final GuidancePricing pricing;

    GuidanceBudget(JdbcTemplate db, GuidancePricing pricing) { this.db = db; this.pricing = pricing; }

    private record Policy(long daily, long monthly, int capacity) {}
    private Policy policy() {
        return db.queryForObject("select daily_nano_usd,monthly_nano_usd,concurrent_turns from guidance_budget_policy where singleton for update",
                (r,n) -> new Policy(r.getLong(1),r.getLong(2),r.getInt(3)));
    }

    /** Called with the account/session locked, inside the same transaction as the charge. */
    @Transactional(propagation=Propagation.MANDATORY)
    public void admit(UUID session, boolean initial) {
        Policy policy = policy();
        if (policy.capacity() == 0) throw limited();
        int occupied = db.queryForObject("""
                select count(*) from (
                    select s.id::text from document_guidance_session s
                    where s.processing_until>statement_timestamp() and s.id<>?
                    union
                    select coalesce(session_id::text,'call-' || id) from guidance_call_budget
                    where cost_nano_usd is null and sent_at>statement_timestamp()-interval '2 minutes'
                        and session_id is distinct from ?
                ) busy
                """, Integer.class, session, session);
        if (occupied >= policy.capacity()) throw limited();
        if (initial) {
            for (int slot=1;slot<=4;slot++)
                db.update("insert into guidance_call_budget(session_id,slot,reserved_nano_usd) values(?,?,?)",
                        session,slot,pricing.slot(slot).reserve());
        }
        if (db.queryForObject("select count(*) from guidance_reserved_call where session_id=?",
                Integer.class,session) != (initial ? 4 : 2)) {
            throw limited();
        }
        // All live reservations count against both periods, including work admitted before midnight.
        boolean within = Boolean.TRUE.equals(db.queryForObject("""
                with period as (select date_trunc('day',statement_timestamp(),'Asia/Seoul') d,
                    date_trunc('month',statement_timestamp(),'Asia/Seoul') m),
                held as (select coalesce(sum(reserved_nano_usd),0) v from guidance_reserved_call)
                select held.v + coalesce(sum(coalesce(cost_nano_usd,reserved_nano_usd)) filter(where sent_at>=d),0)<=?
                   and held.v + coalesce(sum(coalesce(cost_nano_usd,reserved_nano_usd)),0)<=?
                from period cross join held left join guidance_call_budget on sent_at>=m group by held.v
                """, Boolean.class, policy.daily(), policy.monthly()));
        if (!within) throw limited();
    }

    /** Commit the single-use permission before network I/O. A crash leaves the full reservation charged. */
    public record Dispatch(long id, GuidancePricing.Call rate) {}

    @Transactional
    public Dispatch dispatch(UUID session, UUID attempt, int slot) {
        GuidanceDeadline.boundCurrentSql(db);
        var rate=pricing.slot(slot);
        var valid = db.queryForList("""
                select id from document_guidance_session where id=? and attempt=? and processing_until>clock_timestamp()
                    and state=? for update
                """, UUID.class, session, attempt, slot<=2 ? "INITIAL" : "FOLLOWUP");
        if (valid.isEmpty()) throw limited();
        policy();
        var calls = db.queryForList("""
                update guidance_call_budget b set sent_at=clock_timestamp()
                from document_guidance_session s where b.session_id=s.id and s.id=? and s.attempt=?
                    and s.processing_until>clock_timestamp() and b.slot=? and b.reserved_nano_usd in (?,?)
                    and b.sent_at is null returning b.id
                """, Long.class, session, attempt, slot,rate.reserve(),rate.previousReserve());
        if (calls.size()!=1) throw limited();
        return new Dispatch(calls.getFirst(),rate);
    }

    @Transactional
    public void finish(Dispatch call, RagChatTransport.Observation observation) {
        var usage = observation.usage;
        Integer input=usage.inputTokens(), output=usage.outputTokens(), cached=usage.cachedInputTokens();
        if (!observation.attempted) {
            input=0;
            output=0;
            cached=0;
        }
        if (input!=null && output!=null && cached!=null && cached>=0 && cached<=input
                && input<=call.rate().context() && output>=0 && output<=call.rate().outputLimit()
                && (!call.rate().mixed() || (long)input+output<=call.rate().context())) {
            long cost=call.rate().cost(input,cached,output);
            db.update("""
                    update guidance_call_budget set finished_at=clock_timestamp(),input_tokens=?,cached_tokens=?,
                        output_tokens=?,cost_nano_usd=? where id=? and finished_at is null
                    """, input,cached,output,cost,call.id());
        } else {
            // Unknown usage stays at the reserved ceiling, including errors or an incomplete response.
            db.update("update guidance_call_budget set finished_at=clock_timestamp() where id=? and finished_at is null",call.id());
        }
    }

    private static GuidanceApiException limited() {
        return new GuidanceApiException(HttpStatus.SERVICE_UNAVAILABLE, "GUIDANCE_CAPACITY",
                "현재 AI 상담을 처리할 여유가 없습니다. 잠시 후 다시 시도해 주세요.");
    }
}
