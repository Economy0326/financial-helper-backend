package com.financialhelper.retrieval;

import com.financialhelper.FinancialHelperBackendApplication;
import com.financialhelper.account.*;
import com.financialhelper.consultation.ConsultationInputPrivacy;
import com.financialhelper.source.SourceHashing;
import okhttp3.*;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.Proxy;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.nio.file.StandardOpenOption.*;
import static org.mockito.Mockito.*;

/** Single authorized, disposable real-document trial. No production bean registration. */
public final class ResponsesFollowupTrial extends RagChatTransport {
    private static final Path DATA = Path.of("scripts/evaluation");
    private static final UUID GENERATION = UUID.fromString("b30a5687-518d-44f3-a7e4-68df714cfd1e");
    private static final long CAP = 154_200_000L;
    private final JsonMapper json;
    private final JdbcTemplate db;
    private final PublicDocumentCatalog catalog;
    private final Path out;
    private final String question;
    private final boolean live;
    private final UUID startKey = UUID.randomUUID();
    private UUID owner;
    private final Map<JsonNode,DocumentRagEvidence.Reference> approved = new HashMap<>();
    private final Set<DocumentRagEvidence.Reference> prior = new HashSet<>();
    private int slot;
    private long confirmed;
    private long held;
    private long sessionDbNs;
    private long ledgerNs;
    private String failure = "";
    private final OkHttpClient http = new OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(3)).writeTimeout(Duration.ofSeconds(10)).readTimeout(Duration.ofSeconds(30))
            .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
            .addNetworkInterceptor(chain -> {
                if (!chain.request().tag(AtomicBoolean.class).compareAndSet(false,true)) throw new IOException("Duplicate send");
                return chain.proceed(chain.request());
            }).build();

    private ResponsesFollowupTrial(ApplicationContext app) throws Exception {
        super(URI.create("http://127.0.0.1:1"), "fixture", "unused");
        json=app.getBean(JsonMapper.class);
        db=app.getBean(JdbcTemplate.class);
        catalog=app.getBean(PublicDocumentCatalog.class);
        out=Path.of(System.getenv("RESPONSES_TRIAL_OUTPUT"));
        live="live".equals(System.getenv("RESPONSES_TRIAL_MODE"));
        question=load("consumer-generation-holdout.json").path("cases").valueStream()
                .filter(c -> "G05".equals(c.path("id").asString())).findFirst().orElseThrow().path("question").asString();
        ConsultationInputPrivacy.requireSafe(question);
        var editions=new HashMap<String,JsonNode>();
        for (var doc:load("consumer-initial-editions.json").path("editions")) editions.put(doc.path("url").asString(),doc);
        var stable=load("consumer-initial-search-results.json").path("catalog");
        var expected=new HashMap<String,String>();
        for (var m:load("consumer-paid-preflight-results.json").path("members")) {
            var loc=stable.get(m.path("catalogOrdinal").asInt());
            check(loc.get(3).asBoolean());
            expected.put(loc.get(0).asString()+"#"+loc.get(1).asInt()+"-"+loc.get(2).asInt(),m.path("bodySha256").asString());
        }
        var corpus=app.getBean(DocumentSearchCorpus.class);
        var evidence=app.getBean(DocumentRagEvidence.class);
        var members=corpus.read(GENERATION,null,true);
        check(editions.size()==12 && members.size()==45 && expected.size()==45 && corpus.read(GENERATION).size()==45);
        var seen=new HashSet<String>();
        for (var m:members.values()) {
            var p=m.passage();
            var doc=editions.get(p.url());
            check(doc!=null && p.version()==doc.path("version").asInt());
            String body=db.queryForObject("select normalized_content from source_document where id=?",String.class,p.documentId());
            check(SourceHashing.sha256(body).equals(doc.path("normalizedSha256").asString())
                    && body.substring(p.start(),p.end()).equals(p.body())
                    && SourceHashing.sha256(p.body()).equals(expected.remove(p.url()+"#"+p.start()+"-"+p.end())));
            var e=evidence.read(new DocumentHybridSearch.Result(GENERATION,List.of(),List.of(),List.of(p),0,0,0)).getFirst();
            check(approved.put(key(json.valueToTree(e.model())),evidence.reference(e))==null);
            seen.add(p.url());
        }
        check(seen.size()==12 && expected.isEmpty() && catalog.current(List.copyOf(approved.values())));
        check(db.queryForObject("select count(*) from guidance_call_budget",Integer.class)==0);
    }
    private JsonNode load(String file) throws IOException { return json.readTree(Files.readAllBytes(DATA.resolve(file))); }
    private static void check(boolean ok) { if (!ok) throw new IllegalStateException("Trial invariant failed"); }
    private static JsonNode key(JsonNode p) {
        var copy=(ObjectNode)p.deepCopy(); copy.remove("id"); copy.remove("rank"); return copy;
    }
    private static double ms(long start) { return (System.nanoTime()-start)/1e6; }
    private void record(String name,Object fields) throws IOException {
        try (var file=FileChannel.open(out.resolve(name+".json"), CREATE_NEW, WRITE)) {
            var bytes=ByteBuffer.wrap(json.writeValueAsBytes(fields));
            while (bytes.hasRemaining()) file.write(bytes);
            file.force(true);
        }
    }
    private void recheck() {
        check(GuidanceDeadline.active() && GENERATION.equals(db.queryForObject("select active_id from document_search_pointer where singleton",UUID.class))
                && catalog.current(List.copyOf(prior)) && Boolean.TRUE.equals(db.queryForObject("""
                select exists(select from document_guidance_session s join guidance_call_budget b on b.session_id=s.id
                    where s.account_id=? and s.start_key=? and s.attempt is not null and s.processing_until>clock_timestamp()
                    and b.slot=? and b.sent_at is not null and b.finished_at is null)
                """,Boolean.class,owner,startKey,slot)));
    }

    @Override Completion exchange(String prompt,Map<String,?> payload,Observation obs,Map<String,?> format) throws IOException {
        slot++;
        check(slot<=4 && failure.isEmpty() && held==0 && question.equals(payload.get("question")));
        var params=json.valueToTree(payload);
        check(params.path("selections").isEmpty()==(slot<=2) && params.has("draft")== (slot%2==0));
        var passages=params.path("passages");
        check(passages.isArray() && !passages.isEmpty() && passages.size()<=5);
        for (var p:passages) prior.add(Objects.requireNonNull(approved.get(key(p))));
        var rate=obs.rate;
        check(rate.generation()==(slot%2==1) && rate.outputLimit()==(slot==1?1200:800));
        var adapter=new CountedResponseCandidate(1,rate,prompt,payload,format);
        try {
            var completion=adapter.exchange(rate.cost(18_000,0,rate.outputLimit()),this::recheck,obs,(suffix,body,limit,paid)->{
                check(live);
                boolean counting=paid==null;
                String kind=counting?"count":"generate";
                if (!counting) {
                    int n=json.readTree(Files.readAllBytes(out.resolve(slot+"-count-reply.json"))).path("input").asInt();
                    check(n>0 && n<=18000);
                    held=rate.cost(18000,0,rate.outputLimit());
                    check(confirmed+held<=CAP);
                }
                var request=new Request.Builder().url("https://api.openai.com/v1/responses"+suffix)
                        .tag(AtomicBoolean.class,new AtomicBoolean()).header("Authorization","Bearer "+Objects.requireNonNull(System.getenv("OPENAI_API_KEY")))
                        .post(RequestBody.create(body,MediaType.get("application/json"))).build();
                var call=http.newCall(request);
                record(slot+"-"+kind+"-claim",Map.of("slot",slot,"model",rate.model(),"reservedNanoUsd",held));
                recheck();
                call.timeout().timeout(GuidanceDeadline.limit(limit).toNanos(),TimeUnit.NANOSECONDS);
                if (!counting) paid.attempted=true;
                long start=System.nanoTime();
                try(var reply=call.execute()) {
                    var raw=reply.body().byteStream().readNBytes(32769);
                    check(raw.length<=32768);
                    var result=json.readTree(raw);
                    var usage=result.path("usage");
                    var fields=new LinkedHashMap<String,Object>();
                    fields.put("http",reply.code()); fields.put("ms",ms(start));
                    fields.put("input",counting?result.path("input_tokens"):usage.path("input_tokens"));
                    if (!counting) {
                        fields.put("usage",usage); fields.put("status",result.path("status"));
                        fields.put("model",result.path("model")); fields.put("tier",result.path("service_tier"));
                    }
                    if(!reply.isSuccessful()) fields.put("errorCode",result.at("/error/code").asString(""));
                    record(slot+"-"+kind+"-reply",fields);
                    if(!reply.isSuccessful()) throw new IOException("Provider HTTP "+reply.code());
                    return result;
                }
            });
            if (!rate.generation()) {
                // Record only closed-vocabulary decisions and bounded structural counts.
                var draft=params.path("draft");
                String verdict="INVALID";
                int checked=0;
                try {
                    var review=DocumentRagService.result(completion.content());
                    String tag=review.path("verdict").asString("");
                    if (Set.of("REJECT","FULL","PARTIAL","INSUFFICIENT").contains(tag)) verdict=tag;
                    checked=review.path("checkedPoints").size();
                } catch (RuntimeException invalid) {
                    // The product parser classifies and withholds an invalid response.
                }
                record(slot+"-review",Map.of("verdict",verdict,"checked",checked,
                        "draftStatus",draft.path("status").asString(),"blocks",draft.path("blocks").size(),
                        "questions",draft.path("questions").size()));
            }
            return completion;
        } catch (Exception e) {
            var reason=Objects.toString(e.getMessage(),"");
            failure=Set.of("Meter discrepancy","Unconfirmed rate","OUTPUT_LIMIT","REFUSAL","Response did not complete",
                    "Unexpected answer","Invalid input count","Missing or invalid metering","Trial invariant failed")
                    .contains(reason) ? reason : e.getClass().getSimpleName();
            throw e;
        } finally {
            if(obs.usage.inputTokens()!=null) {
                confirmed+=rate.cost(obs.usage.inputTokens(),obs.usage.cachedInputTokens(),obs.usage.outputTokens());
                held=0;
            }
        }
    }

    private void run(ApplicationContext app) throws Exception {
        var search=app.getBean(DocumentHybridSearch.class);
        var warm=search.searchPublic(question);
        check(GENERATION.equals(warm.indexId()) && !warm.passages().isEmpty());
        record("preflight",Map.of("generation",GENERATION,"editions",12,"chunks",approved.size(),"questionId","G05",
                "warmTop",warm.passages().stream().map(DocumentHybridSearch.Passage::chunkId).toList()));
        if(!live) return;
        var prices=spy(new GuidancePricing(GuidancePricing.GENERATOR));
        for(int n=1;n<=4;n++) {
            var real=prices.slot(n); var capped=spy(real);
            long max=real.cost(18000,0,real.outputLimit());
            doReturn(max).when(capped).reserve(); doReturn(max).when(capped).previousReserve();
            doReturn(capped).when(prices).slot(n);
        }
        check(prices.sessionReserve()==CAP);
        var budget=app.getBean(GuidanceBudget.class);
        GuidanceStudy.field(GuidanceBudget.class,"pricing").set(AopProxyUtils.getSingletonTarget(budget),prices);
        GuidanceStudy.field(GuidanceAllowance.class,"pricing").set(app.getBean(GuidanceAllowance.class),prices);
        var turn=AopProxyUtils.getSingletonTarget(app.getBean(GuidanceTurn.class));
        GuidanceStudy.field(GuidanceTurn.class,"model").set(turn,this);
        var sessionTarget=AopProxyUtils.getSingletonTarget(app.getBean(GuidanceSessions.class));
        var txField=GuidanceStudy.field(GuidanceSessions.class,"tx");
        var original=(TransactionTemplate)txField.get(sessionTarget);
        txField.set(sessionTarget,new TransactionTemplate(original.getTransactionManager(),original) {
            @Override public <T> T execute(TransactionCallback<T> action) {
                long start=System.nanoTime();
                try {return original.execute(action);} finally {sessionDbNs+=System.nanoTime()-start;}
            }
        });
        var billTrace=new ProxyFactory(budget); billTrace.setProxyTargetClass(true);
        billTrace.addAdvice((org.aopalliance.intercept.MethodInterceptor)c->{
            long start=System.nanoTime();
            try {return c.proceed();} finally {ledgerNs+=System.nanoTime()-start;}
        });
        GuidanceStudy.field(GuidanceTurn.class,"budget").set(turn,billTrace.getProxy());
        var trace=new ProxyFactory(search); trace.setProxyTargetClass(true);
        trace.addAdvice((org.aopalliance.intercept.MethodInterceptor)c->{
            long started=System.nanoTime(); var value=c.proceed();
            if(value instanceof DocumentHybridSearch.Result r) record("search-"+slot,Map.of("totalMs",ms(started),
                    "ftsMs",r.keywordNanos()/1e6,"kureMs",r.semanticNanos()/1e6,"fusionMs",r.fusionNanos()/1e6));
            return value;
        });
        GuidanceStudy.field(GuidanceTurn.class,"search").set(turn,trace.getProxy());
        db.update("update guidance_budget_policy set daily_nano_usd=?,monthly_nano_usd=?,concurrent_turns=1 where singleton",CAP,CAP);
        var login=app.getBean(AccountSessionService.class).createSession(AccountProvider.NAVER,UUID.randomUUID().toString(),"fixture");
        owner=login.account().getId();
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                new AccountPrincipal(owner,AccountProvider.NAVER,"fixture"),null,List.of()));
        var api=app.getBean(DocumentApiController.class);
        long start=System.nanoTime();
        var initial=api.start(new DocumentApiController.Start(startKey,question,json.readTree("true"),null)).getBody();
        record("initial",Map.of("state",initial.state(),"choices",initial.questions().size(),"ms",ms(start),
                "sessionDbMs",sessionDbNs/1e6,"callLedgerMs",ledgerNs/1e6));
        if(initial.state()!=GuidanceSessions.State.CHOOSING || initial.questions().isEmpty()) return;
        // Continue only after review of the isolated verified guide and its actual options.
        var choicesPath=out.resolve("reviewed-choices.json");
        long until=System.nanoTime()+Duration.ofMinutes(8).toNanos();
        while(!Files.exists(choicesPath) && System.nanoTime()<until) Thread.sleep(250);
        if(!Files.exists(choicesPath)) return;
        var selected=json.readTree(Files.readAllBytes(choicesPath));
        if(!selected.isArray() || selected.size()!=initial.questions().size()) return;
        var choices=new ArrayList<DocumentApiController.Selection>();
        for(int i=0;i<selected.size();i++) {
            var q=initial.questions().get(i); int pos=selected.get(i).asInt(-1);
            check(pos>=0 && pos<q.options().size());
            choices.add(new DocumentApiController.Selection(q.id(),q.options().get(pos).id()));
        }
        start=System.nanoTime(); sessionDbNs=0; ledgerNs=0;
        var last=api.submit(initial.id(),new DocumentApiController.Submission(choices)).getBody();
        record("follow",Map.of("state",last.state(),"ms",ms(start),"sessionDbMs",sessionDbNs/1e6,"callLedgerMs",ledgerNs/1e6));
        if(last.state()!=GuidanceSessions.State.READY || !last.questions().isEmpty()) return;
        var reports=app.getBean(SavedGuidanceReports.class);
        start=System.nanoTime();
        check(reports.save(last.id()).equals(last.id()) && reports.save(last.id()).equals(last.id()) &&
                reports.read(last.id()).guide().equals(last.guide()));
        record("saved",Map.of("dbMs",ms(start),"used",api.usage().used(),"slots",slot));
        if (out.getFileName().toString().equals("responses-diagnostic-v2")) {
            var browser=new ProcessBuilder("node",DATA.resolve("guidance-trial-print.cjs").toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
            browser.environment().keySet().removeIf(k->!Set.of("PATH","SYSTEMROOT","TEMP","TMP","USERPROFILE",
                    "LOCALAPPDATA","APPDATA","WINDIR","COMSPEC","PATHEXT").contains(k.toUpperCase(Locale.ROOT)));
            var process=browser.start();
            try {
                try (var pipe=process.getOutputStream()) {
                    pipe.write(json.writeValueAsBytes(Map.of("port",app.getEnvironment().getRequiredProperty("local.server.port"),
                            "id",last.id(),"cookieName",app.getBean(AccountProperties.class).cookieName(),
                            "token",login.rawToken(),"frontend",System.getenv("RESPONSES_TRIAL_UI"))));
                }
                check(process.waitFor(90,TimeUnit.SECONDS) && process.exitValue()==0 && slot==4);
                record("print",Map.of("verified",true,"slots",slot,"used",api.usage().used()));
            } finally { process.destroyForcibly(); }
        }
    }
    public static void main(String[] args) throws Exception {
        DocumentHybridScenario.verifyIsolation();
        try(var app=SpringApplication.run(FinancialHelperBackendApplication.class,args)) {
            var trial=new ResponsesFollowupTrial(app);
            try {trial.run(app);} finally {
                trial.record("outcome",Map.of("completedSlots",trial.slot,"confirmedNanoUsd",trial.confirmed,
                        "heldNanoUsd",trial.held,"fault",trial.failure,"ledger",trial.db.queryForList("""
                        select slot,reserved_nano_usd,cost_nano_usd,input_tokens,cached_tokens,output_tokens,
                        sent_at is not null as dispatched from guidance_call_budget order by slot
                        """)));
                SecurityContextHolder.clearContext();
            }
        }
    }
}
