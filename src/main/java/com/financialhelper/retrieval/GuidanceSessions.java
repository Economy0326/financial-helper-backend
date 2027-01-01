package com.financialhelper.retrieval;

import com.financialhelper.account.AccountAuthenticationException;
import com.financialhelper.account.AccountConsultationQuotaExceededException;
import com.financialhelper.account.AccountRepository;
import com.financialhelper.account.AccountStatus;
import com.financialhelper.source.SourceHashing;
import org.springframework.http.HttpStatus;
import com.financialhelper.account.AccountSessionService;
import com.financialhelper.consultation.ConsultationInputPrivacy;
import java.time.OffsetDateTime;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.*;

/** Internal entry points. A committed claim is never reclaimed for another outbound attempt. */
@Service
@Transactional(propagation=Propagation.NEVER)
class GuidanceSessions {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(GuidanceSessions.class);
    enum State { INITIAL, CHOOSING, FOLLOWUP, READY, FALLBACK, FAILED, EXPIRED }
    record Choice(UUID questionId,UUID optionId) {}
    record View(UUID id,State state,FinancialGuidance.Guide guide,List<FinancialGuidance.Question> questions,
                OffsetDateTime nextChangeAt) {}
    private record Row(UUID id,State state,String question,String requestHash,String submitted,GuidanceTurn.Verified verified,boolean closed,
                       OffsetDateTime followupUntil,OffsetDateTime retainUntil) {}
    private record Work(UUID id,UUID attempt,String question,List<GuidanceTurn.Selection> choices,
                        List<DocumentRagEvidence.Reference> prior) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final AccountSessionService accounts;
    private final AccountRepository accountRows;
    private final GuidanceAllowance allowance;
    private final GuidanceBudget budget;
    private final Optional<GuidanceTurn> turns;
    private final PublicDocumentCatalog evidence;
    private final JsonMapper json;
    private final Duration turnLimit;

    GuidanceSessions(JdbcTemplate db,PlatformTransactionManager transactions,AccountSessionService accounts,
                     Optional<GuidanceTurn> turns,PublicDocumentCatalog evidence,JsonMapper json,AccountRepository accountRows,
                     GuidanceAllowance allowance, GuidanceBudget budget,
                     @Value("${app.rag.guidance-turn-timeout:90s}") Duration turnLimit) {
        if (turnLimit.toMillis() < 1 || turnLimit.compareTo(GuidanceDeadline.MAX_TURN) > 0)
            throw new IllegalArgumentException("Invalid guidance turn timeout");
        this.turnLimit=turnLimit;
        this.budget=budget;
        this.accountRows=accountRows;
        this.allowance=allowance;
        this.db=db;
        this.tx=new TransactionTemplate(transactions);
        // Admission reads aggregate exposure after acquiring the cross-account policy lock.
        this.tx.setIsolationLevel(TransactionTemplate.ISOLATION_READ_COMMITTED);
        this.accounts=accounts;
        this.turns=turns;
        this.evidence=evidence;
        this.json=json;
    }

    public View start(UUID key,String question,boolean consent) {
        return start(key,question,consent,null);
    }

    record Replacement(UUID id, State state) {}

    public View start(UUID key,String question,boolean consent,Replacement replacement) {
        var deadline=GuidanceDeadline.start(turnLimit);
        UUID owner=owner();
        if (!consent || key==null || question==null || question.isBlank() || question.length()>1500)
            throw GuidanceApiException.invalid();
        String original=question.strip();
        ConsultationInputPrivacy.requireSafe(original);
        UUID candidate=UUID.randomUUID(), attempt=UUID.randomUUID();
        String requestHash=SourceHashing.sha256(key+"\n"+original+(replacement==null ? "" : "\n"+replacement.id()+"\n"+replacement.state()));
        UUID session=tx.execute(t -> {
            deadline.boundSql(db);
            accountRows.findForUpdate(owner).filter(a -> a.getStatus()==AccountStatus.ACTIVE)
                    .orElseThrow(AccountAuthenticationException::required);
            var existing=db.queryForList("select id from document_guidance_session where account_id=? and start_key=?",
                    UUID.class,owner,key);
            if (!existing.isEmpty()) {
                Row row=lock(existing.getFirst(),owner);
                boolean matches=row.requestHash()!=null ? requestHash.equals(row.requestHash()) : original.equals(row.question());
                if (!matches) throw conflict();
                return row.id();
            }
            if (turns.isEmpty()) throw GuidanceApiException.unavailable();
            Recoverable current=current(owner);
            if (current==null ? replacement!=null : !new Replacement(current.id(),current.state()).equals(replacement))
                throw conflict();
            if (current!=null && (current.state()==State.INITIAL || current.state()==State.FOLLOWUP)) throw conflict();
            var day=allowance.day();
            int used=allowance.used(owner,day);
            if (used>=GuidanceAllowance.LIMIT) throw new AccountConsultationQuotaExceededException(day.midnight());
            if (current!=null) close(owner,current.id());
            int inserted=db.update("""
                    insert into document_guidance_session(id,account_id,start_key,question,state,attempt,expires_at,
                        charge_day,daily_slot,request_hash,processing_until,retain_until)
                    select ?,?,?,?,'INITIAL',?,?,?,?,?,statement_timestamp()+? * interval '1 millisecond',? where clock_timestamp()<?
                    """,candidate,owner,key,original,attempt,day.midnight(),day.date(),used+1,requestHash,
                    deadline.remaining().toMillis(),day.midnight(),day.midnight());
            if (inserted!=1) throw conflict();
            budget.admit(candidate,true);
            deadline.remaining();
            return candidate;
        });
        if (candidate.equals(session)) deadline.during(() -> execute(owner,new Work(session,attempt,original,List.of(),List.of()),deadline));
        return view(session);
    }

    record Recoverable(UUID id, State state, OffsetDateTime nextChangeAt) {}
    public Recoverable recoverable() {
        UUID owner=owner();
        return tx.execute(t -> current(owner));
    }

    private Recoverable current(UUID owner) {
        var ids=db.queryForList("""
                select id from document_guidance_session where account_id=? and state in ('INITIAL','CHOOSING','FOLLOWUP','READY')
                for update
                """,UUID.class,owner);
        if (ids.isEmpty()) return null;
        UUID id=ids.getFirst();
        Row row=lock(id,owner);
        if (row.state()==State.EXPIRED || row.state()==State.FAILED) return null;
        if (row.verified()!=null && !evidence.current(row.verified().basis())) {
            fail(id,owner);
            return null;
        }
        return new Recoverable(id,row.state(),row.retainUntil());
    }

    public void end(UUID id) {
        UUID owner=owner();
        tx.executeWithoutResult(t -> {
            Row row=lock(id,owner);
            if (row.state()==State.INITIAL || row.state()==State.FOLLOWUP) throw conflict();
            if (row.state()==State.EXPIRED) throw new GuidanceApiException(HttpStatus.GONE,"GUIDANCE_CLOSED","이미 종료된 상담입니다.");
            close(owner,id);
        });
    }

    private void close(UUID owner,UUID id) {
        db.update(GuidanceRetention.CLOSE+" where account_id=? and id=?",owner,id);
    }

    public View byStartKey(UUID key) {
        if (key==null) throw GuidanceApiException.invalid();
        UUID owner=owner();
        var ids=db.queryForList("select id from document_guidance_session where account_id=? and start_key=?",
                UUID.class, owner, key);
        if (ids.isEmpty()) throw missing();
        return view(ids.getFirst());
    }

    public View view(UUID id) {
        UUID owner=owner();
        return tx.execute(t -> {
            Row row=lock(id,owner);
            if (row.state()!=State.CHOOSING && row.state()!=State.READY && row.state()!=State.FALLBACK)
                return new View(id,row.state(),null,List.of(),row.retainUntil());
            if (!evidence.current(row.verified().basis())) {
                fail(id,owner);
                return new View(id,State.FAILED,null,List.of(),null);
            }
            var d=row.verified().draft();
            return new View(id,row.state(),evidence.withPublicationDetails(d.guide()),row.state()==State.CHOOSING?d.questions():List.of(),
                    row.retainUntil());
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
        var deadline=GuidanceDeadline.start(turnLimit);
        UUID owner=owner();
        if (choices==null || choices.isEmpty() || choices.size()>5) throw conflict();
        var ids=new TreeMap<UUID,UUID>();
        for (var c:choices) {
            if (c==null || c.questionId()==null || c.optionId()==null || ids.put(c.questionId(),c.optionId())!=null)
                throw conflict();
        }
        String selection=json.writeValueAsString(ids);
        Work work=tx.execute(t -> {
            deadline.boundSql(db);
            Row row=lock(id,owner);
            if (row.state()==State.EXPIRED) return null;
            if (row.submitted()!=null && json.readTree(selection).equals(json.readTree(row.submitted()))) return null;
            if (row.closed()) throw new GuidanceApiException(HttpStatus.GONE,"FOLLOWUP_CLOSED","추가질문 제출 기한이 지났습니다.");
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
            if (turns.isEmpty()) throw GuidanceApiException.unavailable();
            int claimed=db.update("""
                    update document_guidance_session set state='FOLLOWUP',attempt=?,submitted=?::jsonb,
                        processing_until=statement_timestamp()+? * interval '1 millisecond'
                    where id=? and account_id=? and expires_at>clock_timestamp()
                    """,attempt,selection,deadline.remaining().toMillis(),id,owner);
            if (claimed!=1) throw new GuidanceApiException(HttpStatus.GONE,"FOLLOWUP_CLOSED","추가질문 제출 기한이 지났습니다.");
            budget.admit(id,false);
            deadline.remaining();
            return new Work(id,attempt,row.question(),List.copyOf(answers),row.verified().basis());
        });
        if (work!=null) deadline.during(() -> execute(owner,work,deadline));
        return view(id);
    }

    private void execute(UUID owner,Work w,GuidanceDeadline deadline) {
        var billing=new GuidanceTurn.Billing(w.id(),w.attempt());
        var trace=billing.trace();
        try {
            var verified=turns.orElseThrow().run(w.question(),w.choices(),w.prior(),() -> {
                deadline.remaining();
                return ownsAttempt(owner,w);
            },
                    billing);
            boolean initial=w.choices().isEmpty();
            String next=verified.draft().questions().isEmpty()?"READY":"CHOOSING";
            trace.stage=GuidanceTrace.Stage.SAVE;
            tx.executeWithoutResult(t -> {
                deadline.boundSql(db);
                db.queryForObject("select id from document_guidance_session where id=? and account_id=? for update",
                        UUID.class,w.id(),owner);
                trace.stage=GuidanceTrace.Stage.FINAL_EVIDENCE;
                if (!evidence.current(verified.basis())) throw conflict();
                trace.stage=GuidanceTrace.Stage.SAVE;
                deadline.remaining();
                String destination=initial ? "verified" : "final_verified";
                int saved=db.update("""
                        update document_guidance_session set state=case when ?='CHOOSING' and expires_at<=clock_timestamp() then 'READY' else ? end,
                            %s=?::jsonb,attempt=null,processing_until=null,
                            retain_until=case when expires_at<=statement_timestamp()
                                then statement_timestamp()+interval '10 minutes' else expires_at end
                        where id=? and account_id=? and attempt=? and processing_until>clock_timestamp()
                        """.formatted(destination),next,next,json.writeValueAsString(verified),w.id(),owner,w.attempt());
                if (saved!=1) {
                    trace.stage=GuidanceTrace.Stage.STALE_ATTEMPT;
                    throw conflict();
                }
            });
        } catch (IOException | RuntimeException unavailable) {
            LOG.warn(
                    "guidance_failure stage={} code={} blocks={} checked={}",
                    trace.stage, trace.code(unavailable,deadline), trace.blocks, trace.checked);
            db.update("""
                    update document_guidance_session set state=case when state='FOLLOWUP' then 'READY' else 'FAILED' end,
                        attempt=null,processing_until=null where id=? and account_id=? and attempt=?
                    """,w.id(),owner,w.attempt());
        }
    }

    private Row lock(UUID id,UUID owner) {
        db.update(GuidanceRetention.INTERRUPT+" and id=? and account_id=?",id,owner);
        var rows=db.query("""
                select case when state='READY' and submitted is not null and final_verified is null then 'FALLBACK' else state end as state,
                       question,request_hash,submitted::text,coalesce(final_verified,verified)::text as verified,
                    expires_at, greatest(retain_until,processing_until) as retain_until, expires_at<=clock_timestamp() as closed,
                       (state='EXPIRED' or (retain_until<=clock_timestamp() and attempt is null)) as expired
                from document_guidance_session where id=? and account_id=? for update
                """,(r,n) -> {
            if (r.getBoolean("expired")) return new Row(id,State.EXPIRED,null,r.getString("request_hash"),null,null,true,null,null);
            String v=r.getString("verified");
            return new Row(id,State.valueOf(r.getString("state")),r.getString("question"),r.getString("request_hash"),r.getString("submitted"),
                    v==null?null:json.readValue(v,GuidanceTurn.Verified.class),r.getBoolean("closed"),
                    r.getObject("expires_at",OffsetDateTime.class), r.getObject("retain_until",OffsetDateTime.class));
        },id,owner);
        if (rows.isEmpty()) throw missing();
        Row row=rows.getFirst();
        if (row.state()==State.EXPIRED) db.update(GuidanceRetention.EXPIRE+" and id=? and account_id=?",id,owner);
        return row;
    }

    private void fail(UUID id,UUID owner) {
        LOG.warn("guidance_failure stage=STORED_EVIDENCE code=RECHECK_FAILED blocks=0 checked=0");
        db.update("update document_guidance_session set state='FAILED',verified=null,final_verified=null,attempt=null,processing_until=null where id=? and account_id=?",id,owner);
    }

    // NEVER excludes an outer database transaction, but Spring can still synchronize JDBC/JPA
    // resources until the turn returns. Finish both reads before waiting on HTTP.
    private boolean ownsAttempt(UUID owner, Work work) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            GuidanceDeadline.boundCurrentSql(db);
            return db.queryForObject("""
                select exists(select from document_guidance_session s join account a on a.id=s.account_id
                where s.id=? and s.account_id=? and a.status='ACTIVE' and s.attempt=? and s.processing_until>clock_timestamp())
                """,Boolean.class,work.id(),owner,work.attempt());
        }));
    }

    private UUID owner() {
        return tx.execute(status -> accounts.currentAccountId().orElseThrow(AccountAuthenticationException::required));
    }
    private static GuidanceApiException missing() {
        return new GuidanceApiException(HttpStatus.NOT_FOUND,"GUIDANCE_NOT_FOUND","상담을 찾을 수 없습니다.");
    }
    private static GuidanceApiException conflict() { return new GuidanceApiException(HttpStatus.CONFLICT,"GUIDANCE_CONFLICT","현재 상담 상태나 선택이 요청과 일치하지 않습니다."); }
}
