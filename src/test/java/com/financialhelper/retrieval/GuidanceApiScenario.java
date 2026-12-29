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
    static final String Q="솔다리 시연지원에서 접수 내역은 어떻게 확인하나요?";
    record User(UUID id,String token) {}
    record Reply(int code,JsonNode body) {}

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

    User user() {
        var session=accounts.createSession(AccountProvider.NAVER,UUID.randomUUID().toString(),"시연");
        return new User(session.account().getId(),session.rawToken());
    }

    Reply call(User user,String path,Object input) throws Exception {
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

    static Map<String,Object> start(UUID key) { return Map.of("question",Q,"startKey",key,"consent",true); }
    int used(User user) throws Exception { return call(user,"guidance/usage",null).body().get("used").asInt(); }

    private static Map<String,Object> startReplacing(UUID key,JsonNode existing) {
        var request=new HashMap<>(start(key));
        request.put("replacement",Map.of("id",existing.get("id").asString(),"state",existing.get("state").asString()));
        return request;
    }

    /** Product beans, real search and ledger; only OpenAI is a synthetic HTTP peer. */
    void countedSession() throws Exception {
        var owner=user();
        var key=UUID.randomUUID();
        policy(600_000_000L,5_000_000_000L,1);
        peer.respond(input -> GuidanceSessionScenario.reply(input,1));
        var first=call(owner,"guidance",start(key)).body();
        check("CHOOSING".equals(first.path("state").asString("")),"verified synthetic first turn");
        UUID id=UUID.fromString(first.get("id").asString());
        String path="guidance/"+id;
        check(call(owner,"guidance/start-status",Map.of("startKey",key)).body().equals(first),"recover verified choice");
        var q=first.get("questions").get(0);
        var selected=Map.of("choices",List.of(Map.of("questionId",q.get("id"),"optionId",q.at("/options/0/id"))));
        var last=call(owner,path+"/answers",selected).body();
        check("READY".equals(last.path("state").asString("")) && last.get("guide").get("blocks").size()==3,"verified follow-up");
        check(call(owner,path+"/answers",selected).body().equals(last),"idempotent follow-up");
        check(call(owner,path+"/report",Map.of()).code()==200 && call(owner,path+"/report",Map.of()).code()==200,"idempotent save");
        check(call(owner,"guidance/reports/"+id,null).body().get("guide").equals(last.get("guide")),"saved citations and publication");
        check(used(owner)==1 && peer.inputCounts.get()==4 && peer.requests.size()==4,"four counts, four creates, one charge");
        check(peer.requests.get(2).at("/selections/0/label").equals(q.at("/options/0/label")),"server-restored selection");
        check(Boolean.TRUE.equals(db.queryForObject("""
                select count(*)=4 and count(cost_nano_usd)=4 and sum(reserved_nano_usd)=154200000
                    and sum(cost_nano_usd)=1313000 from guidance_call_budget where session_id=?
                """,Boolean.class,id)),"four bounded and settled slots");
        System.out.println("VERIFIED Responses controller, real hybrid follow-up, saved citations, recovery and counted ledger");
    }

    void emptyAndQuota() throws Exception {
        peer.respond(i -> { throw new AssertionError("empty corpus called model"); });
        var a=user();
        sessionBootstrap(a);
        retiredStarts(a);
        var key=UUID.randomUUID();
        var attempt=start(key);
        check(call(null,"guidance",attempt).code()==401 && call(null,"guidance/usage",null).code()==401,"anonymous guidance blocked");
        var denied=http.send(HttpRequest.newBuilder(base.resolve("official-documents/search")).POST(
                HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.discarding());
        check(denied.statusCode()==403 && denied.headers().firstValue("Cache-Control").orElse("").contains("no-store"),"CSRF enforced");
        var oversized = JSON.writeValueAsBytes(Map.of("question", "x".repeat(262144)));
        var chunked = HttpRequest.newBuilder(base.resolve("official-documents/search"))
                .header("Cookie", "XSRF-TOKEN=" + csrf).header("X-XSRF-TOKEN", csrf)
                .header("Content-Type", "application/json").timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.ByteArrayInputStream(oversized)));
        var rejected = http.send(chunked.build(), HttpResponse.BodyHandlers.ofByteArray());
        check(rejected.statusCode() == 413 && JSON.readTree(rejected.body()).at("/error/code").asString().equals("REQUEST_TOO_LARGE"),
                "public search bounds JSON with no declared length");
        check(call(null,"official-documents/search",Map.of("question","x".repeat(2001))).code()==400,
                "public question character limit");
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
                else check(result.code()==409,"parallel starts require fresh confirmation");
            }
        }
        check(success.size()==1 && used(a)==1,"parallel starts claim only one intent");
        var firstKey=success.getFirst();
        var previous=call(a,"guidance",start(firstKey));
        var second=startReplacing(UUID.randomUUID(),previous.body());
        check(call(a,"guidance",second).code()==200 && used(a)==2,"confirmed replacement");
        var current=call(a,"guidance/recoverable",null).body().get("current");
        check(call(a,"guidance",startReplacing(UUID.randomUUID(),previous.body())).code()==409 && used(a)==2,"stale confirmation");
        check(call(a,"guidance",start(firstKey)).code()==410,"old start key fenced");
        var accepted=UUID.randomUUID();
        var third=startReplacing(accepted,current);
        var replay=call(a,"guidance",third);
        check(replay.code()==200 && call(a,"guidance",third).body().equals(replay.body()) && used(a)==3,"replay after exhaustion");
        check(call(a,"guidance",startReplacing(UUID.randomUUID(),replay.body())).code()==429,"fourth charge rejected");
        check(call(a,"guidance",Map.of("startKey",accepted,"question","다른 질문","consent",true)).code()==409,"key conflict");
        var b=user();
        check(call(b,"guidance/"+replay.body().get("id").asString(),null).code()==404,"foreign owner");
        var lookup=Map.of("startKey",accepted);
        var recovered=call(a,"guidance/start-status",lookup);
        check(recovered.code()==200 && recovered.body().equals(replay.body()),"lost response recovered by key");
        var active=call(a,"guidance/recoverable",null).body().get("current");
        check(active.get("id").equals(replay.body().get("id")) &&
                Set.copyOf(active.propertyNames()).equals(Set.of("id","state","nextChangeAt")),"single private recovery");
        check(call(null,"guidance/recoverable",null).code()==401 && call(null,"guidance/start-status",lookup).code()==401,"anonymous recovery denied");
        check(call(b,"guidance/recoverable",null).body().get("current").isNull() && call(b,"guidance/start-status",lookup).code()==404,"private recovery metadata");
        var day=db.queryForObject("select charge_day from document_guidance_session where account_id=? and start_key=?",LocalDate.class,a.id(),accepted);
        check(OffsetDateTime.parse(active.get("nextChangeAt").asString()).toInstant().equals(day.plusDays(1).atStartOfDay(GuidanceAllowance.SEOUL).toInstant()),"one Seoul midnight");
        db.update("update document_guidance_session set retain_until=clock_timestamp() where account_id=? and start_key=?",a.id(),accepted);
        check(call(a,"guidance/start-status",lookup).code()==410 && call(a,"guidance",third).code()==410 && used(a)==3,"expired key cannot create or charge");
        check(call(b,"guidance",start(accepted)).code()==200 && used(b)==1,"independent account");
        db.update("update document_guidance_session set charge_day=charge_day-1 where account_id=?",a.id());
        check(used(a)==0 && call(a,"guidance",start(UUID.randomUUID())).code()==200 && used(a)==1,"new day allowance");
        var before=GuidanceAllowance.Day.at(Instant.parse("2026-11-30T14:59:59.999Z"));
        var after=GuidanceAllowance.Day.at(Instant.parse("2026-11-30T15:00:00Z"));
        check(before.date().plusDays(1).equals(after.date()) && before.midnight().toInstant()
                .equals(Instant.parse("2026-11-30T15:00:00Z")),"Seoul boundary");
        terminalRaces();
        peer.calls(0);
        System.out.println("VERIFIED public empty results, auth, CSRF, validation, atomic rollback, one concurrent start, verified replacement and quota 3 and Seoul day");
    }

    private static List<Reply> race(Callable<Reply> left, Callable<Reply> right) throws Exception {
        var gate=new CountDownLatch(1);
        try (var pool=Executors.newFixedThreadPool(2)) {
            var a=pool.submit(() -> { gate.await(); return left.call(); });
            var b=pool.submit(() -> { gate.await(); return right.call(); });
            gate.countDown();
            return List.of(a.get(60,TimeUnit.SECONDS),b.get(60,TimeUnit.SECONDS));
        }
    }

    private void terminalRaces() throws Exception {
        var owner=user();
        var key=UUID.randomUUID();
        var starts=race(() -> call(owner,"guidance",start(key)),() -> call(owner,"guidance",start(key)));
        check(starts.getFirst().body().get("id").equals(starts.getLast().body().get("id")) && used(owner)==1,"same key concurrent start");
        var initial=call(owner,"guidance",start(key)).body();
        String path="guidance/"+initial.get("id").asString();
        var replacement=startReplacing(UUID.randomUUID(),initial);
        db.execute("create function fixture_reject_replacement() returns trigger language plpgsql as $$begin raise exception 'fixture'; end$$");
        db.execute("create trigger fixture_reject_replacement before insert on document_guidance_session for each row execute function fixture_reject_replacement()");
        try {
            check(call(owner,"guidance",replacement).code()==500 && used(owner)==1 && call(owner,path,null).body().equals(initial),
                    "failed replacement restores old verified guide and charge");
        } finally {
            db.execute("drop trigger fixture_reject_replacement on document_guidance_session");
            db.execute("drop function fixture_reject_replacement()");
        }
        var replies=race(() -> call(owner,path+"/report",Map.of()),() -> call(owner,"guidance",replacement));
        boolean saved=replies.getFirst().code()==200;
        check(saved ? replies.getLast().code()==409 && used(owner)==1 : replies.getFirst().code()==410 && replies.getLast().code()==200 && used(owner)==2,
                "save versus replace has one winner");
        check(call(owner,path,null).code()==410,"late view cannot undo terminal action");

        var second=user();
        var session=call(second,"guidance",start(UUID.randomUUID())).body();
        String target="guidance/"+session.get("id").asString();
        var terminal=race(() -> call(second,target+"/report",Map.of()),() -> call(second,target+"/end",Map.of()));
        boolean stored=terminal.getFirst().code()==200;
        check(stored ? terminal.getLast().code()==410 : terminal.getLast().code()==204 && terminal.getFirst().code()==410,"save versus end has one winner");
        check(call(second,"guidance/recoverable",null).body().get("current").isNull() && used(second)==1,"terminal session stays closed");
        check(call(second,"guidance/reports",null).body().get("items").size()==(stored?1:0),"only explicit successful save persists");

        var third=user();
        var expired=call(third,"guidance",start(UUID.randomUUID())).body().get("id").asString();
        try(var conn=Objects.requireNonNull(db.getDataSource()).getConnection();var pool=Executors.newSingleThreadExecutor()) {
            conn.setAutoCommit(false);
            try(var ps=conn.prepareStatement("update document_guidance_session set expires_at=clock_timestamp(),retain_until=clock_timestamp() where id=?")) {
                ps.setObject(1,UUID.fromString(expired)); ps.executeUpdate();
            }
            var save=pool.submit(() -> call(third,"guidance/"+expired+"/report",Map.of()));
            conn.commit();
            check(save.get(30,TimeUnit.SECONDS).code()==410 && call(third,"guidance/reports",null).body().get("items").isEmpty(),"midnight fences save");
        }
        System.out.println("VERIFIED replacement rollback, terminal races, concurrent same key and expiry at save");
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
            String report = root + "/reports/" + UUID.randomUUID();
            for (String path : List.of("account/me", "account/consultations", root + "/topics",
                    root + "/" + UUID.randomUUID(), root + "/reports", report)) {
                check(call(viewer, path, null).code() == 403, "retired GET blocked: " + path);
            }
            check(request(viewer, report, "DELETE", null).code() == 403, "retired report DELETE blocked");
        }
        check(used(owner) == 0, "retired requests do not charge the account");
        check(db.queryForObject("select count(*) from saved_guidance_report where account_id=?",
                Long.class, owner.id()) == 0L, "retired requests do not save guidance");
        peer.calls(0);
    }

    void published(Runnable restrict,Runnable restore) throws Exception {
        budgetProtection();
        User a=user();
        peer.respond(i -> {throw new AssertionError("search used model");});
        var results=call(null,"official-documents/search",Map.of("question",Q));
        check(results.code()==200 && !results.body().isEmpty() && results.body().toString().contains("접수 내역"),"anonymous excerpts");
        var signed=call(a,"official-documents/search",Map.of("question",Q));
        check(signed.code()==200 && signed.body().equals(results.body()),"signed public search");
        String directory="official-documents?title="+java.net.URLEncoder.encode("솔다리",java.nio.charset.StandardCharsets.UTF_8);
        check(call(null,directory+"&forGuidance=true",null).body().get("documents").size()==1,"AI-permitted publication listed");
        restrict.run();
        check(call(null,directory,null).body().get("documents").size()==1
                && call(null,directory+"&forGuidance=true",null).body().get("documents").isEmpty(),"current usage limits AI directory only");
        var limited=call(null,"official-documents/search",Map.of("question",Q));
        boolean restricted=false;
        for(var hit:limited.body()) if(hit.at("/document/url").asString().endsWith("/01-bridge")) {
            check(hit.get("excerpts").isEmpty(),"no excerpt permission"); restricted=true;
        }
        check(restricted && used(a)==0,"metadata only");
        restore.run();
        peer.calls(0);

        peer.respond(i -> GuidanceSessionScenario.reply(i,1));
        var initialKey=UUID.randomUUID();
        var initial=call(a,"guidance",start(initialKey));
        check(initial.body().get("state").asString().equals("CHOOSING"),"initial HTTP");
        String id=initial.body().get("id").asString();
        JsonNode q=initial.body().get("questions").get(0);
        var choice=Map.of("questionId",q.get("id").asString(),"optionId",q.at("/options/0/id").asString());
        check(call(a,"guidance/"+id+"/answers", Map.of("choices",List.of(Map.of("questionId",choice.get("questionId"),
                "optionId",choice.get("optionId"),"label","조작")))).code()==400,"untrusted choice text");
        check(call(a,"guidance/"+id+"/report",Map.of()).code()==409,"unfinished report cannot be saved");
        check(call(a,"guidance",start(UUID.randomUUID())).code()==409 && used(a)==1,"unconfirmed replacement keeps current");
        check(call(a,"guidance/start-status",Map.of("startKey",initialKey)).body().equals(initial.body()),"original verified choices restored");
        db.update("""
                insert into document_guidance_session(id,account_id,start_key,state,expires_at,retain_until,charge_day,daily_slot)
                select gen_random_uuid(),account_id,gen_random_uuid(),'EXPIRED',expires_at,retain_until,charge_day,slot
                from document_guidance_session cross join generate_series(2,3) slot where id=?
                """,UUID.fromString(id));
        peer.respond(i -> {
            if(!i.has("draft")) db.update("update document_guidance_session set expires_at=clock_timestamp()-interval '1 second',retain_until=clock_timestamp()-interval '1 second' where id=?",UUID.fromString(id));
            return GuidanceSessionScenario.reply(i,0);
        });
        var answer=Map.of("choices",List.of(choice));
        check(call(a,"guidance/"+id+"/answers",answer).body().get("state").asString().equals("READY"),"accepted before midnight finishes");
        check(call(a,"guidance/"+id+"/answers",answer).code()==200 && used(a)==3,"followup replay after midnight");
        peer.calls(2);
        var grace=db.queryForObject("select extract(epoch from retain_until-clock_timestamp()) from document_guidance_session where id=?",Double.class,UUID.fromString(id));
        check(grace>550 && grace<=600,"only a late completed result gets ten minutes");
        savedReports(a,UUID.fromString(id),restrict,restore);
        peer.calls(2);
        var fallbackOwner=user();
        peer.respond(i -> GuidanceSessionScenario.reply(i,1));
        var offer=call(fallbackOwner,"guidance",start(UUID.randomUUID())).body();
        String fallbackPath="guidance/"+offer.get("id").asString();
        var fq=offer.get("questions").get(0);
        var selected=Map.of("choices",List.of(Map.of("questionId",fq.get("id").asString(),"optionId",fq.at("/options/0/id").asString())));
        peer.respond(i -> null);
        var fallback=call(fallbackOwner,fallbackPath+"/answers",selected);
        check(fallback.body().get("state").asString().equals("FALLBACK") && fallback.body().get("guide").equals(offer.get("guide"))
                && fallback.body().get("questions").isEmpty(),"failed followup restores verified initial guide only");
        check(call(fallbackOwner,fallbackPath+"/answers",selected).body().equals(fallback.body()) && used(fallbackOwner)==1,"followup failure cannot retry");
        peer.calls(1);
        check(call(fallbackOwner,fallbackPath+"/report",Map.of()).code()==200,"initial verified fallback can be saved");
        // A worker may return after another request fenced its expired attempt.
        peer.respond(i -> GuidanceSessionScenario.reply(i,1));
        var late=call(fallbackOwner,"guidance",start(UUID.randomUUID())).body();
        String lateId=late.get("id").asString();
        var item=late.get("questions").get(0);
        var answers=Map.of("choices",List.of(Map.of("questionId",item.get("id").asString(),"optionId",item.at("/options/0/id").asString())));
        peer.respond(i -> {
            db.update("update document_guidance_session set processing_until=clock_timestamp() where id=?",UUID.fromString(lateId));
            try {
                check(call(fallbackOwner,"guidance/"+lateId,null).body().get("state").asString().equals("FALLBACK"),"timeout restores first guide");
                check(call(fallbackOwner,"guidance/"+lateId+"/end",Map.of()).code()==204,"owner closes fallback during late response");
            } catch (Exception error) { throw new AssertionError(error); }
            return GuidanceSessionScenario.reply(i,0);
        });
        check(call(fallbackOwner,"guidance/"+lateId+"/answers",answers).code()==410 &&
                call(fallbackOwner,"guidance/recoverable",null).body().get("current").isNull(),"late worker cannot resurrect ended fallback");
        peer.calls(1);
        System.out.println("VERIFIED followup failure, original verified guide, no duplicate call and explicit save");
        System.out.println("VERIFIED public search without charge/model, excerpt rights, exhausted account followup, midnight completion and retention");
    }

    private void budgetProtection() throws Exception {
        long four=4*HistoricalGuidancePricing.MINI_RESERVE;
        long oneActual=151500L; // 80 standard + 20 cached input tokens, 20 output tokens
        var owners=List.of(user(),user());
        var requests=List.of(start(UUID.randomUUID()),start(UUID.randomUUID()));
        peer.fixtureUsage(Map.of("prompt_tokens",100,"completion_tokens",20,"prompt_tokens_details",Map.of("cached_tokens",20)));
        // Prior-month unknown spend must survive without drawing against this month.
        db.update("""
                insert into guidance_call_budget(slot,reserved_nano_usd,sent_at)
                values (1,?,date_trunc('month',clock_timestamp(),'Asia/Seoul')-interval '1 second')
                """,four);
        policy(four,four,8);
        peer.respond(i -> GuidanceSessionScenario.reply(i,1));
        try {
            var replies=race(() -> call(owners.get(0),"guidance",requests.get(0)),
                    () -> call(owners.get(1),"guidance",requests.get(1)));
            int winner=replies.getFirst().code()==200 ? 0 : 1;
            var owner=owners.get(winner);
            var other=owners.get(1-winner);
            var offer=replies.get(winner).body();
            var id=UUID.fromString(offer.get("id").asString());
            check(offer.get("state").asString().equals("CHOOSING") && replies.get(1-winner).code()==503
                    && used(owner)==1 && used(other)==0,"atomic cross-account budget admission");
            peer.calls(2);
            check(db.queryForObject("select count(*) from guidance_call_budget where session_id=? and cost_nano_usd=? and cached_tokens=20",
                    Integer.class,id,oneActual)==2,"exact usage settlement");
            check(db.queryForObject("select count(*) from guidance_reserved_call where session_id=?",Integer.class,id)==2,"followup funds held");
            policy(four-1,10*four,8);
            check(call(owner,"guidance",startReplacing(UUID.randomUUID(),offer)).code()==503 && used(owner)==1,
                    "daily cap rolls back replacement and charge");
            policy(10*four,four-1,8);
            check(call(other,"guidance",start(UUID.randomUUID())).code()==503 && used(other)==0,"independent monthly cap");
            check(call(owner,"guidance",requests.get(winner)).body().equals(offer),"exhaustion allows replay");
            check(call(null,"official-documents/search",Map.of("question",Q)).code()==200,"free search during exhaustion");
            peer.calls(2);
            policy(four/2+2*oneActual,four/2+2*oneActual,1);
            var entered=new CountDownLatch(1);
            var release=new CountDownLatch(1);
            peer.respond(i -> {
                if (!i.has("draft")) {
                    entered.countDown();
                    try { check(release.await(12,TimeUnit.SECONDS),"capacity probe released"); }
                    catch (InterruptedException e) { throw new AssertionError(e); }
                }
                return GuidanceSessionScenario.reply(i,0);
            });
            var question=offer.get("questions").get(0);
            var selection=Map.of("choices",List.of(Map.of("questionId",question.get("id").asString(),
                    "optionId",question.at("/options/0/id").asString())));
            try(var executor=Executors.newSingleThreadExecutor()) {
                var response=executor.submit(() -> call(owner,"guidance/"+id+"/answers",selection));
                try {
                    if (!entered.await(60,TimeUnit.SECONDS)) {
                        String result="pending";
                        if (response.isDone()) {
                            var reply=response.get();
                            result=reply.code()+"/"+reply.body().path("state").asString("")+"/"
                                    +reply.body().at("/error/code").asString("");
                        }
                        throw new AssertionError("pre-funded followup missing at peer: "+result+", sent slots="
                                +db.queryForObject("select count(sent_at) from guidance_call_budget where session_id=?",Integer.class,id)
                                +", held="+db.queryForObject("select coalesce(sum(reserved_nano_usd),0) from guidance_reserved_call",Long.class)
                                +", in-flight="+db.queryForObject("select count(*) from document_guidance_session where processing_until>clock_timestamp()",Integer.class));
                    }
                    policy(10*four,10*four,1);
                    check(call(other,"guidance",start(UUID.randomUUID())).code()==503 && used(other)==0,
                            "no charge when concurrent turn occupies the only slot");
                } finally { release.countDown(); }
                check(response.get(60,TimeUnit.SECONDS).body().get("state").asString().equals("READY"),"funded followup finishes");
            }
            check(used(owner)==1 && db.queryForObject("select sum(cost_nano_usd) from guidance_call_budget where session_id=?",
                    Long.class,id)==4*oneActual,"four calls, one charge");
            peer.calls(2);
            peer.respond(i -> null);
            var failed=call(other,"guidance",requests.get(1-winner));
            check(failed.body().get("state").asString().equals("FAILED"),"unknown provider usage");
            UUID failedId=UUID.fromString(failed.body().get("id").asString());
            check(db.queryForObject("select reserved_nano_usd from guidance_call_budget where session_id=? and finished_at is not null and cost_nano_usd is null",
                    Long.class,failedId)==HistoricalGuidancePricing.MINI_RESERVE,"uncertain response charged at full ceiling");
            check(db.queryForObject("select count(*) from guidance_reserved_call where session_id=?",Integer.class,failedId)==0,
                    "never dispatched slots released");
            check(call(other,"guidance",requests.get(1-winner)).body().equals(failed.body()) && used(other)==1,"uncertain response not retried");
            peer.calls(1);
            var next=user();
            check(call(next,"guidance",start(UUID.randomUUID())).code()==503 && used(next)==0,
                    "uncertain send briefly retains capacity");
            policy(four+4*oneActual,10*four,8);
            db.update("update document_guidance_session set charge_day=charge_day-1 where id=?",failedId);
            check(call(next,"guidance",start(UUID.randomUUID())).code()==503 && used(next)==0,
                    "model spend uses send day independently of account charge day");
            db.update("""
                    update guidance_call_budget set sent_at=date_trunc('day',clock_timestamp(),'Asia/Seoul')-interval '1 second'
                    where session_id=? and sent_at is not null
                    """,failedId);
            peer.respond(i -> GuidanceSessionScenario.reply(i,0));
            var fresh=call(next,"guidance",start(UUID.randomUUID()));
            check(fresh.code()==200 && used(next)==1,
                    "previous Seoul day no longer consumes today's funds");
            policy(0,0,0);
            String path="guidance/"+fresh.body().get("id").asString();
            check(call(next,path,null).code()==200 && call(next,path+"/report",Map.of()).code()==200,
                    "free view and explicit save with zero budget");
            String saved="guidance/reports/"+fresh.body().get("id").asString();
            check(call(next,saved,null).code()==200 && request(next,saved,"DELETE",null).code()==204 && used(next)==1,
                    "free saved guide access and deletion");
            peer.calls(2);
        } finally { policy(100_000_000_000L,100_000_000_000L,8); }
        System.out.println("VERIFIED global day/month reservation, capacity race, funded followup, known/unknown settlement and free search");
    }

    private void policy(long daily,long monthly,int capacity) {
        db.update("update guidance_budget_policy set daily_nano_usd=?,monthly_nano_usd=?,concurrent_turns=? where singleton",daily,monthly,capacity);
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
        var cite=guide.at("/blocks/0/citations/0");
        var publication=db.queryForMap("select organization_name, published_at::text as published from source_document where id=? and document_version=?",
                doc,cite.get("version").asInt());
        check(java.util.Objects.equals(cite.path("organization").asString(null), publication.get("organization_name"))
                && java.util.Objects.equals(cite.path("published").asString(null), publication.get("published")),
                "citation metadata belongs to the cited edition");
        db.update("update source_document set status='SUPERSEDED',superseded_at=clock_timestamp() where id=?",doc);
        try {
            var historical=call(user,detail,null);
            check(historical.code()==200 && guide.equals(historical.body().get("guide")),"historic guide and citations unchanged");
        } finally { db.update("update source_document set status='ACTIVE',superseded_at=null where id=?",doc); }
        restrict.run();
        try {
            check(call(user,"guidance/recoverable",null).body().get("current").isNull(),"withdrawn basis excluded from recovery list");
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
