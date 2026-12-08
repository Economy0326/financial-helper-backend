package com.financialhelper.retrieval;

import com.financialhelper.account.AccountAuthenticationException;
import com.financialhelper.account.AccountConsultationQuotaExceededException;
import com.financialhelper.account.AccountRepository;
import com.financialhelper.account.AccountStatus;
import com.financialhelper.source.SourceHashing;
import org.springframework.http.HttpStatus;
import com.financialhelper.account.AccountSessionService;
import com.financialhelper.consultation.ConsultationInputPrivacy;
import java.time.LocalDate;
import java.time.OffsetDateTime;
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
    enum State { INITIAL, CHOOSING, FOLLOWUP, READY, FAILED, EXPIRED }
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
    private final Optional<GuidanceTurn> turns;
    private final PublicDocumentCatalog evidence;
    private final JsonMapper json;

    GuidanceSessions(JdbcTemplate db,PlatformTransactionManager transactions,AccountSessionService accounts,
                     Optional<GuidanceTurn> turns,PublicDocumentCatalog evidence,JsonMapper json,AccountRepository accountRows,GuidanceAllowance allowance) {
        this.accountRows=accountRows;
        this.allowance=allowance;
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
            throw GuidanceApiException.invalid();
        String original=question.strip();
        ConsultationInputPrivacy.requireSafe(original);
        UUID candidate=UUID.randomUUID(), attempt=UUID.randomUUID();
        String requestHash=SourceHashing.sha256(key+"\n"+original);
        UUID session=tx.execute(t -> {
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
            var day=allowance.day();
            int used=allowance.used(owner,day);
            if (used>=GuidanceAllowance.LIMIT) throw new AccountConsultationQuotaExceededException(day.midnight());
            db.update("""
                    insert into document_guidance_session(id,account_id,start_key,question,state,attempt,expires_at,
                        charge_day,daily_slot,request_hash,processing_until,retain_until)
                    values(?,?,?,?,'INITIAL',?,?,?,?,?,clock_timestamp()+interval '2 minutes',?)
                    """,candidate,owner,key,original,attempt,day.midnight(),day.date(),used+1,requestHash,
                    day.midnight().plusDays(1));
            return candidate;
        });
        if (candidate.equals(session)) execute(owner,new Work(session,attempt,original,List.of(),List.of()));
        return view(session);
    }

    record Recoverable(UUID id, LocalDate day, int slot, State state, OffsetDateTime nextChangeAt) {}

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public List<Recoverable> recoverable() {
        record Candidate(Recoverable summary,String basis) {}
        var candidates=db.query("""
                select id, charge_day, daily_slot, case when state='CHOOSING' and expires_at<=statement_timestamp()
                    then 'READY' else state end as state,
                    case when processing_until is not null then processing_until
                         when state='CHOOSING' and expires_at>statement_timestamp() then expires_at
                         else retain_until end as next_change_at,
                    (coalesce(final_verified,verified)->'basis')::text as basis
                from document_guidance_session where account_id=? and charge_day is not null
                  and retain_until>statement_timestamp() and state in ('INITIAL','CHOOSING','FOLLOWUP','READY')
                  and (processing_until is null or processing_until>statement_timestamp())
                order by charge_day desc, daily_slot desc
                """, (rs,n) -> new Candidate(new Recoverable(rs.getObject("id",UUID.class),rs.getObject("charge_day",LocalDate.class),
                rs.getInt("daily_slot"),State.valueOf(rs.getString("state")),rs.getObject("next_change_at",OffsetDateTime.class)),
                rs.getString("basis")), owner());
        return candidates.stream().filter(c -> c.summary().state()==State.INITIAL || (c.basis()!=null
                && evidence.current(List.of(json.readValue(c.basis(),DocumentRagEvidence.Reference[].class)))))
                .map(Candidate::summary).toList();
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
            if (row.state()!=State.CHOOSING && row.state()!=State.READY)
                return new View(id,row.state(),null,List.of(),null);
            if (!evidence.current(row.verified().basis())) {
                fail(id,owner);
                return new View(id,State.FAILED,null,List.of(),null);
            }
            var d=row.verified().draft();
            return new View(id,row.state(),d.guide(),row.state()==State.CHOOSING?d.questions():List.of(),
                    row.state()==State.CHOOSING?row.followupUntil():row.retainUntil());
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
                        processing_until=clock_timestamp()+interval '2 minutes'
                    where id=? and account_id=? and expires_at>clock_timestamp()
                    """,attempt,selection,id,owner);
            if (claimed!=1) throw new GuidanceApiException(HttpStatus.GONE,"FOLLOWUP_CLOSED","추가질문 제출 기한이 지났습니다.");
            return new Work(id,attempt,row.question(),List.copyOf(answers),row.verified().basis());
        });
        if (work!=null) execute(owner,work);
        return view(id);
    }

    private void execute(UUID owner,Work w) {
        try {
            var verified=turns.orElseThrow().run(w.question(),w.choices(),w.prior(),() -> Boolean.TRUE.equals(db.queryForObject("""
                    select exists(select from document_guidance_session s join account a on a.id=s.account_id
                    where s.id=? and s.account_id=? and a.status='ACTIVE' and s.attempt=? and s.processing_until>clock_timestamp())
                    """,Boolean.class,w.id(),owner,w.attempt())));
            boolean initial=w.choices().isEmpty();
            String next=verified.draft().questions().isEmpty()?"READY":"CHOOSING";
            tx.executeWithoutResult(t -> {
                if (!evidence.current(verified.basis())) throw conflict();
                String destination=initial ? "verified" : "final_verified";
                db.update("""
                        update document_guidance_session set state=case when ?='CHOOSING' and expires_at<=clock_timestamp() then 'READY' else ? end,
                            %s=?::jsonb,attempt=null,processing_until=null
                        where id=? and account_id=? and attempt=? and processing_until>clock_timestamp()
                        """.formatted(destination),next,next,json.writeValueAsString(verified),w.id(),owner,w.attempt());
            });
        } catch (IOException | RuntimeException unavailable) {
            db.update("""
                    update document_guidance_session set state='FAILED',attempt=null,processing_until=null,verified=null,final_verified=null
                    where id=? and account_id=? and attempt=?
                    """,w.id(),owner,w.attempt());
        }
    }

    private Row lock(UUID id,UUID owner) {
        db.update(GuidanceRetention.INTERRUPT+" and id=? and account_id=?",id,owner);
        var rows=db.query("""
                select state,question,request_hash,submitted::text,coalesce(final_verified,verified)::text as verified,
                    expires_at, retain_until, expires_at<=clock_timestamp() as closed,retain_until<=clock_timestamp() as expired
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
        if (row.state()==State.CHOOSING && row.closed()) {
            db.update("update document_guidance_session set state='READY' where id=?",id);
            return new Row(id,State.READY,row.question(),row.requestHash(),null,row.verified(),true,row.followupUntil(),row.retainUntil());
        }
        return row;
    }

    private void fail(UUID id,UUID owner) {
        db.update("update document_guidance_session set state='FAILED',verified=null,final_verified=null,attempt=null,processing_until=null where id=? and account_id=?",id,owner);
    }

    private UUID owner() { return accounts.currentAccountId().orElseThrow(AccountAuthenticationException::required); }
    private static GuidanceApiException missing() {
        return new GuidanceApiException(HttpStatus.NOT_FOUND,"GUIDANCE_NOT_FOUND","상담을 찾을 수 없습니다.");
    }
    private static GuidanceApiException conflict() { return new GuidanceApiException(HttpStatus.CONFLICT,"GUIDANCE_CONFLICT","현재 상담 상태나 선택이 요청과 일치하지 않습니다."); }
}
