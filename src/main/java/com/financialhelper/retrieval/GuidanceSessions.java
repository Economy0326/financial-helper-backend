package com.financialhelper.retrieval;

import com.financialhelper.account.AccountAuthenticationException;
import com.financialhelper.account.AccountSessionService;
import com.financialhelper.consultation.ConsultationInputPrivacy;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.*;

/** Internal entry points. A committed claim is never reclaimed for another outbound attempt. */
@Service
@ConditionalOnProperty(name="app.rag.enabled",havingValue="true")
@Transactional(propagation=Propagation.NEVER)
class GuidanceSessions {
    enum State { INITIAL, CHOOSING, FOLLOWUP, READY, FAILED, EXPIRED }
    record Choice(UUID questionId,UUID optionId) {}
    record View(UUID id,State state,FinancialGuidance.Guide guide,List<FinancialGuidance.Question> questions) {}
    private record Row(UUID id,State state,String question,String submitted,GuidanceTurn.Verified verified) {}
    private record Work(UUID id,UUID attempt,String question,List<GuidanceTurn.Selection> choices,
                        List<DocumentRagEvidence.Reference> prior) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final AccountSessionService accounts;
    private final GuidanceTurn turns;
    private final DocumentRagEvidence evidence;
    private final JsonMapper json;

    GuidanceSessions(JdbcTemplate db,PlatformTransactionManager transactions,AccountSessionService accounts,
                     GuidanceTurn turns,DocumentRagEvidence evidence,JsonMapper json) {
        this.db=db;
        this.tx=new TransactionTemplate(transactions);
        this.accounts=accounts;
        this.turns=turns;
        this.evidence=evidence;
        this.json=json;
    }

    public View start(UUID key,String question,boolean consent) {
        UUID owner=owner();
        if (!consent || key==null || question==null || question.isBlank() || question.length()>1500)
            throw new IllegalArgumentException("Invalid consultation start");
        String original=question.strip();
        ConsultationInputPrivacy.requireSafe(original);
        UUID candidate=UUID.randomUUID(), attempt=UUID.randomUUID();
        // The daily quota will join the winning INSERT in this transaction when the public API opens.
        UUID session=tx.execute(t -> {
            int created=db.update("""
                    insert into document_guidance_session(id,account_id,start_key,question,state,attempt,expires_at)
                    values(?,?,?,?,'INITIAL',?,(date_trunc('day',now() at time zone 'Asia/Seoul')+interval '1 day')
                        at time zone 'Asia/Seoul') on conflict(account_id,start_key) do nothing
                    """,candidate,owner,key,original,attempt);
            if (created==1) return candidate;
            UUID existing=db.queryForObject("select id from document_guidance_session where account_id=? and start_key=?",
                    UUID.class,owner,key);
            Row row=lock(existing,owner);
            if (row.state()!=State.EXPIRED && !original.equals(row.question())) throw conflict();
            return existing;
        });
        if (candidate.equals(session)) execute(owner,new Work(session,attempt,original,List.of(),List.of()));
        return view(session);
    }

    public View view(UUID id) {
        UUID owner=owner();
        return tx.execute(t -> {
            Row row=lock(id,owner);
            if (row.state()!=State.CHOOSING && row.state()!=State.READY)
                return new View(id,row.state(),null,List.of());
            if (!evidence.current(row.verified().basis())) {
                fail(id,owner);
                return new View(id,State.FAILED,null,List.of());
            }
            var d=row.verified().draft();
            return new View(id,row.state(),d.guide(),row.state()==State.CHOOSING?d.questions():List.of());
        });
    }

    public View skip(UUID id) {
        UUID owner=owner();
        tx.executeWithoutResult(t -> {
            Row row=lock(id,owner);
            if ((row.state()==State.READY && row.submitted()==null) || row.state()==State.EXPIRED) return;
            if (row.state()!=State.CHOOSING) throw conflict();
            if (!evidence.current(row.verified().basis())) { fail(id,owner); return; }
            db.update("update document_guidance_session set state='READY' where id=? and account_id=?",id,owner);
        });
        return view(id);
    }

    public View submit(UUID id,List<Choice> choices) {
        UUID owner=owner();
        if (choices==null || choices.isEmpty() || choices.size()>5) throw conflict();
        var ids=new TreeMap<UUID,UUID>();
        for (var c:choices) {
            if (c==null || c.questionId()==null || c.optionId()==null || ids.put(c.questionId(),c.optionId())!=null)
                throw conflict();
        }
        String selection=json.writeValueAsString(ids);
        Work work=tx.execute(t -> {
            Row row=lock(id,owner);
            if (row.state()==State.EXPIRED) return null;
            if (row.submitted()!=null && json.readTree(selection).equals(json.readTree(row.submitted()))) return null;
            if (row.state()!=State.CHOOSING) throw conflict();
            var answers=new ArrayList<GuidanceTurn.Selection>();
            for (var q:row.verified().draft().questions()) {
                UUID selected=ids.get(q.id());
                if (selected==null) continue;
                var option=q.options().stream().filter(o -> o.id().equals(selected)).findFirst()
                        .orElseThrow(GuidanceSessions::conflict);
                answers.add(new GuidanceTurn.Selection(q.prompt(),option.label()));
            }
            if (answers.size()!=ids.size()) throw conflict();
            if (!evidence.current(row.verified().basis())) { fail(id,owner); return null; }
            UUID attempt=UUID.randomUUID();
            db.update("update document_guidance_session set state='FOLLOWUP',attempt=?,submitted=?::jsonb where id=? and account_id=?",
                    attempt,selection,id,owner);
            return new Work(id,attempt,row.question(),List.copyOf(answers),row.verified().basis());
        });
        if (work!=null) execute(owner,work);
        return view(id);
    }

    private void execute(UUID owner,Work w) {
        try {
            var verified=turns.run(w.question(),w.choices(),w.prior(),() -> Boolean.TRUE.equals(db.queryForObject("""
                    select exists(select from document_guidance_session s join account a on a.id=s.account_id
                    where s.id=? and s.account_id=? and a.status='ACTIVE' and s.attempt=? and s.expires_at>now())
                    """,Boolean.class,w.id(),owner,w.attempt())));
            boolean initial=w.choices().isEmpty();
            String next=verified.draft().questions().isEmpty()?"READY":"CHOOSING";
            tx.executeWithoutResult(t -> {
                if (!evidence.current(verified.basis())) throw conflict();
                String destination=initial ? "verified" : "final_verified";
                db.update("""
                        update document_guidance_session set state=?,%s=?::jsonb,attempt=null
                        where id=? and account_id=? and attempt=? and expires_at>clock_timestamp()
                        """.formatted(destination),next,json.writeValueAsString(verified),w.id(),owner,w.attempt());
            });
        } catch (IOException | RuntimeException unavailable) {
            db.update("""
                    update document_guidance_session set state='FAILED',attempt=null,verified=null,final_verified=null
                    where id=? and account_id=? and attempt=?
                    """,w.id(),owner,w.attempt());
        }
    }

    private Row lock(UUID id,UUID owner) {
        var rows=db.query("""
                select state,question,submitted::text,coalesce(final_verified,verified)::text as verified,
                    expires_at<=clock_timestamp() as expired
                from document_guidance_session where id=? and account_id=? for update
                """,(r,n) -> {
            if (r.getBoolean("expired")) return new Row(id,State.EXPIRED,null,null,null);
            String v=r.getString("verified");
            return new Row(id,State.valueOf(r.getString("state")),r.getString("question"),r.getString("submitted"),
                    v==null?null:json.readValue(v,GuidanceTurn.Verified.class));
        },id,owner);
        if (rows.isEmpty()) throw new NoSuchElementException("Consultation unavailable");
        Row row=rows.getFirst();
        if (row.state()==State.EXPIRED) db.update(EXPIRE+" and id=? and account_id=?",id,owner);
        return row;
    }

    private static final String EXPIRE="""
            update document_guidance_session set state='EXPIRED',question=null,submitted=null,verified=null,final_verified=null,attempt=null
            where state<>'EXPIRED' and expires_at<=clock_timestamp()
            """;

    @Scheduled(fixedDelay=3600000)
    public void expire() { db.update(EXPIRE); }

    private void fail(UUID id,UUID owner) {
        db.update("update document_guidance_session set state='FAILED',verified=null,final_verified=null,attempt=null where id=? and account_id=?",id,owner);
    }

    private UUID owner() { return accounts.currentAccountId().orElseThrow(AccountAuthenticationException::required); }
    private static IllegalArgumentException conflict() { return new IllegalArgumentException("Invalid consultation transition or choice"); }
}
