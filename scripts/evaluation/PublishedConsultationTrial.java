package com.financialhelper.retrieval;

import com.financialhelper.FinancialHelperBackendApplication;
import com.financialhelper.account.AccountProperties;
import com.financialhelper.source.SourceHashing;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.net.URI;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** One synthetic owner on an independently restored published snapshot. The request, parser,
 * wire transport, accounting, and HTTP controllers are the product implementations. */
public final class PublishedConsultationTrial extends ResponsesTransport {
    private final Path dir = Path.of(System.getenv("FINAL_TRIAL_DIR"));
    private final JsonMapper json;
    private final JdbcTemplate db;
    private final JsonNode frozen;
    private final GuidancePricing pricing;
    private final Set<JsonNode> allowed = new HashSet<>();
    private final DocumentRagEvidence evidence;
    private final List<DocumentRagEvidence.Reference> references = new ArrayList<>();
    private int slot, limit;
    private long sessionDbNs;
    private record Sample(double ms, Object result) {}
    private static final Path FILES = Path.of("scripts/evaluation");
    private static final long CAP = 154_200_000L;
    private final boolean live = "live".equals(System.getenv("FINAL_TRIAL_MODE"));
    private static final boolean V2 = "2".equals(System.getenv("FH_FINAL_VERSION"));
    private static final boolean INDEPENDENT = "independent".equals(System.getenv("FH_FINAL_VERSION"));
    private static final boolean DATE_REPLAY = V2 && "date-replay".equals(System.getenv("FINAL_TRIAL_MODE"));
    private static final String DATABASE = INDEPENDENT ? "fh_independent_24" : V2 ? (DATE_REPLAY ? "fh_final13_ai_v2_replay" : "fh_final13_ai_v2") : "fh_final13_ai";
    private static final long CAMPAIGN_BUDGET = INDEPENDENT ? 2_384_741_750L : V2 ? 2_946_156_750L : 3_000_000_000L;
    private final boolean replay = DATE_REPLAY || "replay".equals(System.getenv("FINAL_TRIAL_MODE"));
    private final String caseId = System.getenv("FH_FINAL_CASE");
    private final boolean campaign = caseId != null;

    private PublishedConsultationTrial(ApplicationContext app) throws Exception {
        super(URI.create("https://api.openai.com/v1/responses"), System.getenv().getOrDefault("OPENAI_API_KEY","inert"));
        json=app.getBean(JsonMapper.class);
        db=app.getBean(JdbcTemplate.class);
        pricing=app.getBean(GuidancePricing.class);
        evidence=app.getBean(DocumentRagEvidence.class);
        var protocol=read(FILES.resolve(INDEPENDENT?"independent-run.json":campaign?"final-13-evaluation.json":"published-guidance-freeze.json"));
        if(campaign) {
            var selected=new ArrayList<JsonNode>();
            for(var item:protocol.path("cases"))
                if(caseId.equals(item.path("id").asString()) && (INDEPENDENT || Set.of("direct","conditional","unsupported").contains(item.path("ai").asString(""))))
                    selected.add(item);
            check(selected.size()==1 && dir.getFileName().toString().equals(caseId));
            frozen=selected.getFirst();
            check(app.getBean(GuidanceAllowance.class).admitsPublicTurns()
                && "https://api.openai.com/v1/responses".equals(app.getEnvironment().getRequiredProperty("app.rag.responses-endpoint"))
                && DATABASE.equals(db.queryForObject("select current_database()",String.class)));
        } else frozen=protocol;
        var generation=UUID.fromString(protocol.at(campaign?"/generation":"/corpus/generation").asString());
        check(generation.equals(db.queryForObject("select active_id from document_search_pointer where singleton",UUID.class)));
        var urls=campaign?Set.<String>of():Set.copyOf(Files.readAllLines(Path.of(System.getenv("VERIFY_SYNC"),"published-urls.txt")));
        var editions=new HashMap<String,JsonNode>();
        for(var doc:read(FILES.resolve("consumer-initial-editions.json")).path("editions"))
            if(urls.contains(doc.path("url").asString())) editions.put(doc.path("url").asString(),doc);
        var seen=new HashSet<String>();
        var corpus=app.getBean(DocumentSearchCorpus.class);
        var members=corpus.read(generation,null,true);
        check((campaign ? members.size()==44 : editions.size()==8 && members.size()==32) && corpus.read(generation).keySet().equals(members.keySet()));
        for(var member:members.values()) {
            var p=member.passage();
            String body=db.queryForObject("select normalized_content from source_document where id=?",String.class,p.documentId());
            if(campaign) {
                var doc=protocol.path("catalog").path(p.url().substring(p.url().lastIndexOf('=')+1));
                check(SourceHashing.sha256(body).equals(doc.path("sha256").asString()) &&
                    p.bodyHash().equals(doc.path("chunks").path(p.start()+"-"+p.end()).asString()));
            } else {
                var doc=Objects.requireNonNull(editions.get(p.url()));
                check(SourceHashing.sha256(body).equals(doc.path("normalizedSha256").asString()) && p.version()==doc.path("version").asInt());
            }
            check(body.substring(p.start(),p.end()).equals(p.body()) && SourceHashing.sha256(p.body()).equals(p.bodyHash()));
            var e=evidence.read(new DocumentHybridSearch.Result(generation,List.of(),List.of(),List.of(p),0,0,0)).getFirst();
            allowed.add(key(json.valueToTree(e.model())));
            references.add(evidence.reference(e));
            seen.add(p.url());
        }
        check((campaign?seen.size()==13:seen.equals(urls)) && evidence.current(references) && pricing.sessionReserve()==CAP);
        if(campaign) {
            check(db.queryForObject("select count(*) from guidance_call_budget where sent_at is not null and cost_nano_usd is null",Integer.class)==0);
            check(db.queryForObject("select coalesce(sum(cost_nano_usd),0) from guidance_call_budget",Long.class)+CAP<=CAMPAIGN_BUDGET);
        } else check(db.queryForObject("select count(*) from guidance_call_budget",Integer.class)==0);
        record("freeze",frozen);
        record("preflight",Map.of("generation",generation,"published",seen.size(),"members",members.size(),
                "sessionReserveNanoUsd",pricing.sessionReserve(),"live",live));
    }
    private static void check(boolean ok) { if(!ok) throw new IllegalStateException("Published trial invariant failed"); }
    private JsonNode read(Path p) throws IOException { return json.readTree(Files.readAllBytes(p)); }
    private JsonNode key(JsonNode p) {
        var copy=(tools.jackson.databind.node.ObjectNode)p.deepCopy();
        copy.remove("rank"); copy.remove("id"); return copy;
    }
    private void record(String name,Object data) throws IOException {
        Files.write(dir.resolve(name+".json"),json.writeValueAsBytes(data),
                StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,StandardOpenOption.SYNC);
    }
    private static double ms(long started) { return (System.nanoTime()-started)/1e6; }
    @Override JsonNode post(String suffix,byte[] wire,Duration deadline,Observation paid) throws IOException {
        boolean count=paid==null;
        if(count) slot++;
        check((live || replay) && slot>0 && slot<=limit && slot<=4 && (count?"/input_tokens":"").equals(suffix));
        var request=json.readTree(wire);
        var payload=json.readTree(request.path("input").asString());
        if(V2 || INDEPENDENT) {
            check(payload.path("consultationDate").asString().equals(java.time.LocalDate.now(GuidanceAllowance.SEOUL).toString()));
            check(request.path("instructions").asString().contains("consultationDate"));
            for(var p:payload.path("passages")) check(!p.path("published").asString("").isBlank());
        }
        var rate=pricing.slot(slot);
        check(rate.model().equals(request.path("model").asString()) && frozen.path("question").equals(payload.path("question"))
              && payload.has("draft")==!rate.generation() && payload.path("selections").isEmpty()==(slot<=2));
        var passages=payload.path("passages");
        check(passages.isArray() && passages.size()>0 && passages.size()<=5 && evidence.current(references));
        for(var p:passages) check(allowed.contains(key(p)));
        if(!count) {
            var official=read(dir.resolve(slot+"-count-reply.json")).at("/result/input_tokens");
            check(official.isInt() && official.asInt()>0 && official.asInt()<=18_000 &&
                    request.path("max_output_tokens").asInt()==rate.outputLimit() &&
                    rate.cost(official.asInt(),0,rate.outputLimit())<=rate.reserve());
        }
        String label=slot+(count?"-count":"-create");
        // CREATE_NEW+SYNC before dispatch is both the private request archive and the no-replay receipt.
        record(label+"-request",request);
        long start=System.nanoTime();
        JsonNode result;
        if(replay) {
            var archive=DATE_REPLAY ? Path.of("var/stack-verify-local/final-13-paid-v1/L13") : dir.resolveSibling("published-consultation-v1");
            var previous=read(archive.resolve(label+"-request.json"));
            if(DATE_REPLAY) {
                check("L13".equals(caseId) && slot<=2);
                var comparable=(tools.jackson.databind.node.ObjectNode)payload.deepCopy();
                comparable.remove("consultationDate");
                check(comparable.equals(json.readTree(previous.path("input").asString())));
                var shape=(tools.jackson.databind.node.ObjectNode)request.deepCopy();
                shape.set("input",previous.get("input")); shape.set("instructions",previous.get("instructions"));
                check(shape.equals(previous));
            } else check(request.equals(previous));
            result=read(archive.resolve(label+"-reply.json")).path("result");
            if(!count) paid.attempted=true;
        } else {
            result=super.post(suffix,wire,deadline,paid);
        }
        record(label+"-reply",new Sample(ms(start),result));
        return result;
    }
    private void observe(ApplicationContext app) throws Exception {
        var turn=AopProxyUtils.getSingletonTarget(app.getBean(GuidanceTurn.class));
        GuidanceStudy.field(GuidanceTurn.class,"model").set(turn,this);
        var search=app.getBean(DocumentHybridSearch.class);
        var trace=new ProxyFactory(search); trace.setProxyTargetClass(true);
        trace.addAdvice((org.aopalliance.intercept.MethodInterceptor)c->{
            long start=System.nanoTime(); var value=c.proceed();
            if(value instanceof DocumentHybridSearch.Result r) record("search-"+slot,new Sample(ms(start),r));
            return value;
        });
        GuidanceStudy.field(GuidanceTurn.class,"search").set(turn,trace.getProxy());
        var sessions=AopProxyUtils.getSingletonTarget(app.getBean(GuidanceSessions.class));
        var field=GuidanceStudy.field(GuidanceSessions.class,"tx");
        var tx=(TransactionTemplate)field.get(sessions);
        field.set(sessions,new TransactionTemplate(tx.getTransactionManager(),tx) {
            @Override public <T>T execute(TransactionCallback<T> op) {
                long start=System.nanoTime();
                try {return tx.execute(op);} finally {sessionDbNs+=System.nanoTime()-start;}
            }
        });
    }
    private void run(ApplicationContext app) throws Exception {
        var api=new GuidanceApiScenario(app,null);
        var owner=api.user();
        long cap=campaign?CAMPAIGN_BUDGET:CAP;
        check(db.update("update guidance_budget_policy set daily_nano_usd=?,monthly_nano_usd=?,concurrent_turns=1 where singleton",cap,cap)==1);
        if(campaign) check(api.call(owner,"guidance/usage",null).body().path("canStart").asBoolean());
        if(!live && !replay) {
            var r=app.getBean(DocumentHybridSearch.class).searchPublic(frozen.path("question").asString());
            check(!r.passages().isEmpty() && api.used(owner)==0);
            return;
        }
        observe(app);
        var key=UUID.randomUUID();
        var input=Map.of("question",frozen.path("question").asString(),"consent",true,"startKey",key);
        limit=2;
        long start=System.nanoTime();
        var initial=api.call(owner,"guidance",input);
        record("initial",new Sample(ms(start),initial));
        record("initial-session-tx-ms",sessionDbNs/1e6);
        limit=0;
        check(initial.code()==200 && api.used(owner)==1);
        var recovery=api.call(owner,"guidance/start-status",Map.of("startKey",key));
        var duplicate=api.call(owner,"guidance",input);
        check(recovery.body().equals(initial.body()) && duplicate.body().equals(initial.body()) && api.used(owner)==1);
        record("initial-recovery",Map.of("used",1,"modelSlots",slot));
        String id=initial.body().path("id").asString();
        var questions=initial.body().path("questions");
        if("READY".equals(initial.body().path("state").asString()) && questions.isEmpty()) {
            saveAndPrint(app,api,owner,id,initial.body().path("guide"));
            return;
        }
        if(!"CHOOSING".equals(initial.body().path("state").asString()) || questions.isEmpty()) return;
        if(campaign && !INDEPENDENT && !"conditional".equals(frozen.path("ai").asString())) {
            check(api.call(owner,"guidance/"+id+"/end",Map.of()).code()==204);
            return;
        }
        // Offline reviewer grades the actual initial report before selecting a frozen-persona option.
        Path decision=dir.resolve("reviewed-choices.json");
        long until=System.nanoTime()+Duration.ofMinutes(8).toNanos();
        while(!Files.exists(decision) && System.nanoTime()<until) Thread.sleep(250);
        if(!Files.exists(decision)) {
            if(V2 || INDEPENDENT) check(api.call(owner,"guidance/"+id+"/end",Map.of()).code()==204);
            return;
        }
        var indices=read(decision);
        if(indices.isEmpty()) {
            if(campaign) check(api.call(owner,"guidance/"+id+"/end",Map.of()).code()==204);
            return;
        }
        check(indices.isArray() && indices.size()==questions.size() && slot==2);
        var choices=new ArrayList<Object>();
        for(int i=0;i<indices.size();i++) {
            var position=indices.get(i);
            var q=questions.get(i);
            check(position.isInt() && position.asInt()>=0 && position.asInt()<q.path("options").size());
            choices.add(Map.of("questionId",q.path("id"),"optionId",q.path("options").get(position.asInt()).path("id")));
        }
        if (INDEPENDENT) {
            long spent=db.queryForObject("select coalesce(sum(cost_nano_usd),0) from guidance_call_budget",Long.class);
            int remaining=24-Integer.parseInt(caseId.substring(1));
            check(db.queryForObject("select count(*) from guidance_call_budget where slot=3 and sent_at is not null",Integer.class)<8);
            check(db.queryForObject("select count(*) from guidance_call_budget where sent_at is not null and cost_nano_usd is null",Integer.class)==0);
            check(spent+74_100_000L+remaining*80_100_000L+(remaining>0?74_100_000L:0)<=CAMPAIGN_BUDGET);
        }
        limit=4; start=System.nanoTime(); sessionDbNs=0;
        var last=api.call(owner,"guidance/"+id+"/answers",Map.of("choices",choices));
        record("follow",new Sample(ms(start),last));
        record("follow-session-tx-ms",sessionDbNs/1e6);
        limit=0;
        if(last.code()!=200 || !"READY".equals(last.body().path("state").asString())) return;
        if(campaign) {
            var repeated=api.call(owner,"guidance/"+id+"/answers",Map.of("choices",choices));
            record("repeated-follow",Map.of("status",repeated.code(),"used",api.used(owner),"slots",slot));
            check(api.used(owner)==1 && slot<=4);
        }
        saveAndPrint(app,api,owner,id,last.body().path("guide"));
    }
    private void saveAndPrint(ApplicationContext app,GuidanceApiScenario api,GuidanceApiScenario.User owner,
                              String id,JsonNode guide) throws Exception {
        int previous=slot;
        long start=System.nanoTime();
        check(api.call(owner,"guidance/"+id+"/report",Map.of()).code()==200);
        record("save-ms",ms(start));
        var saved=api.call(owner,"guidance/reports/"+id,null);
        check(saved.code()==200 && saved.body().path("guide").equals(guide));
        record("read", Map.of("sameGuide",true,"used",api.used(owner),"slots",slot));
        if (INDEPENDENT) {
            // Only the local browser probe reads this private FIFO. No credential file or log.
            var pipe=Path.of("/tmp/fh-browser-print");
            check(Files.getAttribute(pipe,"unix:mode") instanceof Integer mode && (mode & 0170000)==0010000);
            record("print-ready",Map.of("id",id));
            try (var stream=Files.newOutputStream(pipe,StandardOpenOption.WRITE)) {
                stream.write(json.writeValueAsBytes(Map.of("id",id,
                    "cookieName",app.getBean(AccountProperties.class).cookieName(),"token",owner.token())));
            }
            var until=System.nanoTime()+Duration.ofSeconds(100).toNanos();
            while (!Files.exists(dir.resolve("browser-print-ok")) && System.nanoTime()<until) Thread.sleep(200);
            check(Files.exists(dir.resolve("browser-print-ok")) && slot==previous && api.used(owner)==1);
            record("print",Map.of("verified",true,"used",1,"slots",slot));
            return;
        }
        var pb=new ProcessBuilder("node",FILES.resolve("guidance-trial-print.cjs").toString());
        pb.environment().keySet().removeIf(k->!Set.of("PATH","SYSTEMROOT","TEMP","TMP","USERPROFILE",
                "LOCALAPPDATA","APPDATA","WINDIR","COMSPEC","PATHEXT").contains(k.toUpperCase(Locale.ROOT)));
        pb.environment().put("FH_TRIAL_PRINT_STATUS",dir.resolve("print-stages.txt").toString());
        pb.environment().put("NEXT_TELEMETRY_DISABLED","1");
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
        var child=pb.start();
        try {
            try(var pipe=child.getOutputStream()) { pipe.write(json.writeValueAsBytes(Map.of(
                    "port",app.getEnvironment().getRequiredProperty("local.server.port"),"id",id,
                    "cookieName",app.getBean(AccountProperties.class).cookieName(),"token",owner.token(),
                    "frontend",Path.of("build/published-consultation-ui").toRealPath().toString()))); }
            check(child.waitFor(90,TimeUnit.SECONDS) && child.exitValue()==0 && slot==previous && api.used(owner)==1);
            record("print",Map.of("verified",true,"used",1,"slots",slot));
        } finally {child.destroyForcibly();}
    }
    public static void main(String[] args) throws Exception {
        if(System.getenv("FH_FINAL_CASE")==null) DocumentHybridScenario.verifyIsolation();
        else check(((INDEPENDENT?"jdbc:postgresql://fh-cutover-check-db-1:5432/":"jdbc:postgresql://127.0.0.1:15485/")+DATABASE).equals(System.getenv("DB_URL")));
        try(var app=SpringApplication.run(FinancialHelperBackendApplication.class,args)) {
            var trial=new PublishedConsultationTrial(app);
            try {trial.run(app);} finally {
                trial.record("ledger",trial.db.queryForList("""
                    select slot,reserved_nano_usd,cost_nano_usd,input_tokens,cached_tokens,output_tokens,
                    sent_at is not null as claimed from guidance_call_budget order by slot
                    """));
            }
        }
    }
}
