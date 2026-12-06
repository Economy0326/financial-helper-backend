package com.financialhelper.retrieval;

import com.financialhelper.account.*;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static com.financialhelper.retrieval.DocumentRagLoopback.*;

/** Only invoked inside the isolated native runner. Tokens never leave loopback or enter its output. */
final class GuidanceApiScenario {
    private final JdbcTemplate db;
    private final AccountSessionService accounts;
    private final URI base;
    private final HttpClient http=HttpClient.newHttpClient();
    private final String csrf;
    private final String cookieName;
    private final DocumentRagLoopback peer;
    private static final String Q="솔다리 시연지원에서 접수 내역은 어떻게 확인하나요?";
    private record User(UUID id,String token) {}
    private record Reply(int code,JsonNode body) {}

    GuidanceApiScenario(ApplicationContext app,DocumentRagLoopback peer) throws Exception {
        db=app.getBean(JdbcTemplate.class);
        accounts=app.getBean(AccountSessionService.class);
        cookieName=app.getBean(AccountProperties.class).cookieName();
        this.peer=peer;
        base=URI.create("http://127.0.0.1:"+app.getEnvironment().getRequiredProperty("local.server.port")+"/api/v1/");
        var session=http.send(HttpRequest.newBuilder(base.resolve("session")).GET().build(),HttpResponse.BodyHandlers.ofString());
        check(session.statusCode()==200 && session.headers().firstValue("Cache-Control").orElse("").contains("no-store"),"session no-store");
        csrf=session.headers().firstValue("X-XSRF-TOKEN").orElseThrow();
    }

    private User user() {
        var session=accounts.createSession(AccountProvider.NAVER,UUID.randomUUID().toString(),"시연");
        return new User(session.account().getId(),session.rawToken());
    }

    private Reply call(User user,String path,Object input) throws Exception {
        return request(user,path,input==null ? "GET" : "POST",input);
    }

    private Reply request(User user,String path,String method,Object input) throws Exception {
        var request=HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofMinutes(3))
                .header("Cookie","XSRF-TOKEN="+csrf+(user==null?"":"; "+cookieName+"="+user.token()));
        if ("DELETE".equals(method)) request.header("X-XSRF-TOKEN",csrf).DELETE();
        else if (input==null) request.GET();
        else request.header("Content-Type","application/json").header("X-XSRF-TOKEN",csrf)
                .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(input)));
        var reply=http.send(request.build(),HttpResponse.BodyHandlers.ofByteArray());
        check(reply.headers().firstValue("Cache-Control").orElse("").contains("no-store"),"no-store "+path);
        return new Reply(reply.statusCode(),reply.body().length==0?null:JSON.readTree(reply.body()));
    }

    private static Map<String,Object> start(UUID key) { return Map.of("question",Q,"startKey",key,"consent",true); }
    private int used(User user) throws Exception { return call(user,"guidance/usage",null).body().get("used").asInt(); }

    void emptyAndQuota() throws Exception {
        peer.respond(i -> { throw new AssertionError("empty corpus called model"); });
        var a=user();
        sessionBootstrap(a);
        retiredStarts(a);
        historicalReportAccess(a);
        historicalConsultationList(a);
        var key=UUID.randomUUID();
        var attempt=start(key);
        check(call(null,"guidance",attempt).code()==401 && call(null,"guidance/usage",null).code()==401,"anonymous guidance blocked");
        var denied=http.send(HttpRequest.newBuilder(base.resolve("official-documents/search")).POST(
                HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.discarding());
        check(denied.statusCode()==403 && denied.headers().firstValue("Cache-Control").orElse("").contains("no-store"),"CSRF enforced");
        check(call(a,"guidance",Map.of("startKey",key,"question"," ","consent",true)).code()==400,"blank start");
        check(call(a,"guidance",Map.of("startKey",key,"question",Q,"consent",false)).code()==400,"explicit consent");
        check(call(a,"guidance",Map.of("startKey",key,"question",Q,"consent","true")).code()==400,"consent requires a JSON boolean");
        check(call(a,"guidance",Map.of("startKey",key,"question",Q,"consent",true,"used",0)).code()==400,"untrusted fields");
        check(call(a,"guidance",Map.of("startKey",key,"question","fixture@example.invalid","consent",true)).code()==400,"privacy");
        check(call(null,"official-documents/search",Map.of("question",Q)).body().isEmpty()
                && call(null,"official-documents",null).body().get("documents").isEmpty() && used(a)==0,"unpublished corpus");

        // Roll back a real failing INSERT. Its slot and start key must both remain available.
        db.execute("create function fixture_abort_start() returns trigger language plpgsql as $$begin raise exception 'fixture abort'; end$$");
        db.execute("create trigger fixture_abort_start after insert on document_guidance_session for each row execute function fixture_abort_start()");
        try { check(call(a,"guidance",attempt).code()==500 && used(a)==0,"rollback of failed start"); }
        finally { db.execute("drop trigger fixture_abort_start on document_guidance_session"); db.execute("drop function fixture_abort_start()"); }

        var gates=new CountDownLatch(1);
        var keys=List.of(key,UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID());
        var success=new ArrayList<UUID>();
        try(var pool=Executors.newFixedThreadPool(keys.size())) {
            var jobs=keys.stream().map(k -> pool.submit(() -> {gates.await();return call(a,"guidance",start(k));})).toList();
            gates.countDown();
            for(int n=0;n<jobs.size();n++) {
                Reply result=jobs.get(n).get(60,TimeUnit.SECONDS);
                if(result.code()==200) success.add(keys.get(n));
                else check(result.code()==429 && !result.body().at("/error/nextAvailableAt").isNull(),"exhausted");
            }
        }
        check(success.size()==3 && used(a)==3,"five concurrent starts only three charges");
        var accepted=success.getFirst();
        var replay=call(a,"guidance",start(accepted));
        check(replay.code()==200 && replay.body().at("/guide/status").asString().equals("INSUFFICIENT"),"replay after exhaustion");
        check(call(a,"guidance",Map.of("startKey",accepted,"question","다른 질문","consent",true)).code()==409,"key conflict");
        var b=user();
        check(call(b,"guidance/"+replay.body().get("id").asString(),null).code()==404,"foreign owner");
        check(call(b,"guidance",start(accepted)).code()==200 && used(b)==1,"independent account");
        db.update("update document_guidance_session set charge_day=charge_day-1 where account_id=?",a.id());
        check(used(a)==0 && call(a,"guidance",start(UUID.randomUUID())).code()==200 && used(a)==1,"new day allowance");
        var before=GuidanceAllowance.Day.at(Instant.parse("2026-11-30T14:59:59.999Z"));
        var after=GuidanceAllowance.Day.at(Instant.parse("2026-11-30T15:00:00Z"));
        check(before.date().plusDays(1).equals(after.date()) && before.midnight().toInstant()
                .equals(Instant.parse("2026-11-30T15:00:00Z")),"Seoul boundary");
        peer.calls(0);
        System.out.println("VERIFIED public empty results, auth, CSRF, validation, atomic rollback, concurrent 3/5 and Seoul day");
    }

    private void sessionBootstrap(User owner) throws Exception {
        var guestTokens = new com.financialhelper.guest.GuestSessionTokenService();
        String oldCookie = guestTokens.generateRawToken();
        db.update("""
                insert into guest_session(id,token_hash,created_at,expires_at,account_id)
                values (?,?,now(),now()+interval '1 hour',?)
                """, UUID.randomUUID(), guestTokens.hashToken(oldCookie), owner.id());
        var switched = user();
        String guest = com.financialhelper.guest.GuestSessionCookie.NAME + "=" + oldCookie;
        assertBootstrap(guest, null);
        assertBootstrap(guest + "; " + cookieName + "=" + owner.token(), owner);
        String switchedCookies = guest + "; " + cookieName + "=" + switched.token();
        assertBootstrap(switchedCookies, switched);
        accounts.revoke(switched.token());
        assertBootstrap(switchedCookies, null);
        check(used(owner) == 0, "session checks preserve quota");
        peer.calls(0);
    }

    private void assertBootstrap(String cookies, User expected) throws Exception {
        var response = http.send(HttpRequest.newBuilder(base.resolve("session")).header("Cookie", cookies)
                .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        var state = JSON.readTree(response.body());
        check(response.statusCode() == 200 && state.path("guest").asBoolean()
                && !state.has("hasActiveConsultation") && state.path("authenticated").isBoolean()
                && state.get("authenticated").asBoolean() == (expected != null), "session contract");
        if (expected == null) {
            check(state.path("accountId").isNull() && state.path("provider").isNull(),
                    "anonymous session has no account");
        } else {
            check(expected.id().toString().equals(state.path("accountId").asText())
                    && "NAVER".equals(state.path("provider").asText()), "session belongs to current account");
        }
        check(response.headers().firstValue("Cache-Control").orElse("").contains("no-store")
                && !response.headers().firstValue("X-XSRF-TOKEN").orElse("").isBlank(), "session no-store and CSRF");
    }

    private void historicalConsultationList(User owner) throws Exception {
        var guest = UUID.randomUUID();
        var consultation = UUID.randomUUID();
        var job = UUID.randomUUID();
        var information = UUID.randomUUID();
        var action = UUID.randomUUID();
        db.update("insert into guest_session(id,token_hash,created_at,expires_at,account_id) values (?,?,now(),now()+interval '1 day',?)",
                guest, "history-" + guest, owner.id());
        db.update("insert into consultation(id,guest_session_id,account_id,category,status,current_step,created_at,updated_at) " +
                "values (?,?,?,'CARD','COMPLETED','REPORT',now(),now())", consultation, guest, owner.id());
        db.update("insert into analysis_job(id,consultation_id,case_input_revision,follow_up_answer_revision,status,attempt_count,model,created_at,queued_at) " +
                "values (?,?,0,0,'COMPLETED',1,'fixture',now(),now())", job, consultation);
        db.update("insert into consultation_report(id,consultation_id,analysis_job_id,case_input_revision,follow_up_answer_revision,model,result_json,generated_at) " +
                "values (?,?,?,0,0,'fixture','{}',now())", action, consultation, job);
        db.update("insert into information_report(id,consultation_id,case_input_revision,follow_up_answer_revision,candidates_json,snapshot_json,selected_evidence_json,generated_at) " +
                "values (?,?,0,0,'[]','fixture','[]',now())", information, consultation);
        String path = "account/consultations";
        var list = call(owner, path, null);
        var item = list.body().at("/content/0");
        check(list.code() == 200 && list.body().path("totalElements").asInt() == 1
                && consultation.toString().equals(item.path("consultationId").asText())
                && information.toString().equals(item.path("informationReportId").asText())
                && action.toString().equals(item.path("reportId").asText()), "both legacy report types listed once");
        var foreign = call(user(), path, null);
        check(foreign.code() == 200 && foreign.body().path("totalElements").asInt() == 0
                && used(owner) == 0, "legacy history ownership and quota");
        peer.calls(0);
    }

    private void historicalReportAccess(User owner) throws Exception {
        var generation = UUID.randomUUID();
        var snapshot = UUID.randomUUID();
        var report = UUID.randomUUID();
        db.update("""
                insert into retrieval_generation(id,generation_key,representation_config_version,model_identifier,
                    model_revision,tokenizer_identifier,tokenizer_revision,encoding_config_json,index_config_json,metadata_json)
                values (?,?,'fixture','local','1','local','1','{}','{}','{}')
                """, generation, generation.toString());
        db.update("insert into document_claim_snapshot(id,account_id,retrieval_generation_id,question) values (?,?,?,?)",
                snapshot, owner.id(), generation, "synthetic historical report");
        db.update("insert into document_claim_report(id,account_id,snapshot_id) values (?,?,?)", report, owner.id(), snapshot);

        db.execute("alter table report_change_read rename to fixture_unused_change_receipts");
        String reports = "information-evidence-snapshots/reports";
        String path = reports + "/" + report;
        var list = call(owner, reports, null);
        check(list.code() == 200 && list.body().size() == 1
                && report.toString().equals(list.body().get(0).path("reportId").asText()), "historical owner list");
        check(list.body().get(0).size() == 3 && list.body().get(0).hasNonNull("createdAt")
                && "synthetic historical report".equals(list.body().get(0).path("question").asText()), "historical summary fields");
        check(call(owner, reports + "/unread-changes", null).code() == 403
                && call(owner, path + "/changes", null).code() == 403
                && call(owner, path + "/changes/" + UUID.randomUUID() + "/read", Map.of()).code() == 403,
                "personal change routes removed");
        check(call(null, reports, null).code() == 403, "anonymous historical list forbidden");
        var otherList = call(user(), reports, null);
        check(otherList.code() == 200 && otherList.body().isArray() && otherList.body().isEmpty(),
                "historical list restricted to owner");
        var detail = call(owner, path, null);
        check(detail.code() == 200 && "STALE".equals(detail.body().path("status").asText())
                && detail.body().path("evidence").isEmpty(), "historical stale detail");
        var other = user();
        String snapshotPath = "information-evidence-snapshots/" + snapshot;
        var saved = call(owner, snapshotPath, null);
        check(saved.code() == 200 && "STALE".equals(saved.body().path("status").asText())
                && saved.body().path("evidence").isEmpty(), "historical snapshot still checks active generation");
        check(call(other, snapshotPath, null).code() == 404, "historical snapshot owner isolation");
        check(call(other, path, null).code() == 404 && request(other, path, "DELETE", null).code() == 404,
                "historical report owner isolation");
        check(request(owner, path, "DELETE", null).code() == 204 && call(owner, path, null).code() == 404,
                "historical owner deletion");
        check(used(owner) == 0, "historical access preserves quota");
        peer.calls(0);
    }

    private void retiredStarts(User owner) throws Exception {
        String root = "information-evidence-snapshots";
        peer.calls(0);
        for (User viewer : Arrays.asList(null, owner)) {
            String old = "consultations/" + UUID.randomUUID();
            for (String path : List.of("consultations", old + "/situation", old + "/information-report/prepare",
                    root, root + "/" + UUID.randomUUID() + "/report")) {
                int code = call(viewer, path, Map.of("question", Q)).code();
                check(code == 401 || code == 403, "retired start blocked");
            }
            int topics = call(viewer, root + "/topics", null).code();
            check(topics == 401 || topics == 403, "retired topics blocked");
        }
        check(db.queryForObject("select (select count(*) from document_claim_snapshot) + " +
                "(select count(*) from document_claim_report)", Long.class) == 0L
                && used(owner) == 0, "retired requests have no side effects");
        peer.calls(0);
    }

    void published(Runnable restrict,Runnable restore) throws Exception {
        User a=user();
        peer.respond(i -> {throw new AssertionError("search used model");});
        var results=call(null,"official-documents/search",Map.of("question",Q));
        check(results.code()==200 && !results.body().isEmpty() && results.body().toString().contains("접수 내역"),"anonymous excerpts");
        var signed=call(a,"official-documents/search",Map.of("question",Q));
        check(signed.code()==200 && signed.body().equals(results.body()),"signed public search");
        restrict.run();
        var limited=call(null,"official-documents/search",Map.of("question",Q));
        boolean restricted=false;
        for(var hit:limited.body()) if(hit.at("/document/url").asString().endsWith("/01-bridge")) {
            check(hit.get("excerpts").isEmpty(),"no excerpt permission"); restricted=true;
        }
        check(restricted && used(a)==0,"metadata only");
        restore.run();
        peer.calls(0);

        peer.respond(i -> GuidanceSessionScenario.reply(i,1));
        var initial=call(a,"guidance",start(UUID.randomUUID()));
        check(initial.body().get("state").asString().equals("CHOOSING"),"initial HTTP");
        String id=initial.body().get("id").asString();
        JsonNode q=initial.body().get("questions").get(0);
        var choice=Map.of("questionId",q.get("id").asString(),"optionId",q.at("/options/0/id").asString());
        check(call(a,"guidance/"+id+"/answers", Map.of("choices",List.of(Map.of("questionId",choice.get("questionId"),
                "optionId",choice.get("optionId"),"label","조작")))).code()==400,"untrusted choice text");
        check(call(a,"guidance/"+id+"/report",Map.of()).code()==409,"unfinished report cannot be saved");
        var second=call(a,"guidance",start(UUID.randomUUID()));
        check(second.code()==200,"second start");
        peer.respond(i -> null);
        var failure=call(a,"guidance",start(UUID.randomUUID()));
        check(failure.body().get("state").asString().equals("FAILED") && used(a)==3,"model failure retains charge");
        peer.respond(i -> {
            if(!i.has("draft")) db.update("update document_guidance_session set expires_at=clock_timestamp()-interval '1 second' where id=?",UUID.fromString(id));
            return GuidanceSessionScenario.reply(i,0);
        });
        var answer=Map.of("choices",List.of(choice));
        check(call(a,"guidance/"+id+"/answers",answer).body().get("state").asString().equals("READY"),"accepted before midnight finishes");
        check(call(a,"guidance/"+id+"/answers",answer).code()==200 && used(a)==3,"followup replay after midnight");
        peer.calls(2);
        var pending=second.body();
        var q2=pending.get("questions").get(0);
        var id2=UUID.fromString(pending.get("id").asString());
        db.update("update document_guidance_session set expires_at=clock_timestamp()-interval '1 second' where id=?",id2);
        check(call(a,"guidance/"+id2+"/answers",Map.of("choices",List.of(Map.of("questionId",q2.get("id").asString(),
                "optionId",q2.at("/options/0/id").asString())))).code()==410,"new followup closed");
        check(call(a,"guidance/"+id2,null).body().get("state").asString().equals("READY"),"retained first result");
        check(call(a,"guidance/"+id2+"/skip",Map.of()).code()==200,"skip after cutoff");
        peer.calls(2);
        savedReports(a,UUID.fromString(id),restrict,restore);
        peer.calls(2);
        System.out.println("VERIFIED public search without charge/model, excerpt rights, exhausted account followup, midnight completion and retention");
    }

    private void savedReports(User user,UUID id,Runnable restrict,Runnable restore) throws Exception {
        String list="guidance/reports", detail=list+"/"+id, save="guidance/"+id+"/report";
        var other=user();
        var guide=call(user,"guidance/"+id,null).body().get("guide");
        check(call(user,list,null).body().get("items").isEmpty(),"no implicit report");
        check(call(null,list,null).code()==401 && call(other,save,Map.of()).code()==404,"report owner required");
        try(var pool=Executors.newFixedThreadPool(2)) {
            var first=pool.submit(() -> call(user,save,Map.of()));
            var second=pool.submit(() -> call(user,save,Map.of()));
            check(first.get().code()==200 && second.get().code()==200,"concurrent explicit saves");
        }
        var items=call(user,list,null).body().get("items");
        check(items.size()==1 && items.get(0).hasNonNull("savedAt"),"only one dated report");
        check(call(other,detail,null).code()==404 && request(other,detail,"DELETE",null).code()==404,"foreign report protected");
        db.update("update document_guidance_session set retain_until=clock_timestamp() where id=?",id);
        check(call(user,"guidance/"+id,null).code()==410,"temporary guide expired");
        var doc=UUID.fromString(guide.at("/blocks/0/citations/0/documentId").asString());
        db.update("update source_document set status='SUPERSEDED',superseded_at=clock_timestamp() where id=?",doc);
        try {
            var historical=call(user,detail,null);
            check(historical.code()==200 && guide.equals(historical.body().get("guide")),"historic guide and citations unchanged");
        } finally { db.update("update source_document set status='ACTIVE',superseded_at=null where id=?",doc); }
        restrict.run();
        try {
            var denied=call(user,detail,null);
            check(denied.code()==409 && !denied.body().has("guide"),"revoked historical basis withheld");
            check(request(user,detail,"DELETE",null).code()==204 && call(user,detail,null).code()==404,"delete restricted report");
        } finally { restore.run(); }
        check(used(user)==3 && call(user,list,null).body().get("items").isEmpty(),"deletion does not refund charge");
        System.out.println("VERIFIED saved guide opt-in, concurrent saves, ownership, expiry, historical version, revocation and deletion");
    }

    void deadlinesAndSearchFailure() throws Exception {
        User a=user();
        UUID key=UUID.randomUUID();
        peer.respond(input -> {
            if (!input.has("draft")) return GuidanceSessionScenario.reply(input,0);
            db.update("update document_guidance_session set processing_until=clock_timestamp() where account_id=? and start_key=?",a.id(),key);
            try {
                check(call(a,"guidance",start(key)).body().get("state").asString().equals("FAILED"),"expired pending read");
            } catch (Exception e) { throw new AssertionError(e); }
            return review("PARTIAL",1,2,3);
        });
        check(call(a,"guidance",start(key)).body().get("state").asString().equals("FAILED") && used(a)==1,"late reply discarded");
        peer.calls(2);
        peer.respond(input -> {throw new AssertionError("search failure reached model");});
        String manifest=db.queryForObject("select manifest::text from document_search_pointer where singleton",String.class);
        try {
            db.update("update document_search_pointer set manifest=manifest || '{\"fixtureMismatch\":true}'::jsonb where singleton");
            var failed=call(a,"guidance",start(UUID.randomUUID()));
            check(failed.body().get("state").asString().equals("FAILED") && used(a)==2,"search failure charged once");
        } finally { db.update("update document_search_pointer set manifest=?::jsonb where singleton",manifest); }
        peer.calls(0);
        System.out.println("VERIFIED processing deadline, late response fenced and failed search retains charge");
    }

    void pages() throws Exception {
        peer.respond(i -> {throw new AssertionError("catalog called model");});
        var first=call(null,"official-documents?page=0",null).body();
        var second=call(null,"official-documents?page=1",null).body();
        check(first.get("documents").size()==10 && first.get("hasNext").asBoolean() && !second.get("documents").isEmpty(),"10 per page");
        var unique=new HashSet<String>();
        var publicFields=Set.of("id","title","organization","published","lastChecked","url");
        for(var page:List.of(first,second)) for(var doc:page.get("documents")) {
            check(unique.add(doc.get("url").asString()) && publicFields.equals(Set.copyOf(doc.propertyNames())),
                    "unique public documents, only catalog fields");
            var checked=db.queryForObject("""
                    select (last_checked_at at time zone 'Asia/Seoul')::date from source_document
                    where id=? and status='ACTIVE'
                    """,java.time.LocalDate.class,UUID.fromString(doc.get("id").asString()));
            check(checked!=null && checked.toString().equals(doc.get("lastChecked").asString()),"current version and source check date");
        }
        var filter=java.net.URLEncoder.encode("솔다리",java.nio.charset.StandardCharsets.UTF_8);
        var filtered=call(null,"official-documents?title="+filter,null).body().get("documents");
        check(filtered.size()==1 && filtered.get(0).get("title").asString().contains("솔다리"),"literal title search");
        peer.calls(0);
        System.out.println("VERIFIED PostgreSQL directory pagination, title filter and current-version uniqueness");
    }
}
