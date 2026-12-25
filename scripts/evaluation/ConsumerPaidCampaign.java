package com.financialhelper.retrieval;

import com.financialhelper.account.*;
import com.financialhelper.source.SourceHashing;
import okhttp3.OkHttpClient;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import java.net.*;
import java.nio.file.*;
import java.util.*;

import static com.financialhelper.retrieval.ConsumerCampaignMeter.*;

/** Runs the frozen questions against production services in the native disposable cluster. */
public final class ConsumerPaidCampaign {
    private static final Path DATA=Path.of("scripts/evaluation");
    private static final String FREEZE="c0f5b39d991187e3af120605cbd5ade47c5e6abfa8d6e266338adf5052002c34";
    final ApplicationContext app;
    final JdbcTemplate db;
    final DocumentRagEvidence evidence;
    final PublicDocumentCatalog catalog;
    final DocumentHybridSearch search;
    final Path out;
    final UUID generation;
    final Map<JsonNode,DocumentRagEvidence.Reference> allowed=new HashMap<>();
    final ConsumerCampaignMeter meter;
    final RagChatTransport paid;
    final JsonNode plan, rubric;
    volatile boolean semanticOnly;

    static void require(boolean ok,String why) { if(!ok) throw new IllegalStateException(why); }
    static JsonNode read(Path path) throws Exception { return JSON.readTree(Files.readAllBytes(path)); }
    static String digest(Path path) throws Exception { return SourceHashing.sha256(Files.readString(path).replace("\r\n","\n")); }

    private ConsumerPaidCampaign(ApplicationContext app,Path out) throws Exception {
        this(app,out,null);
    }

    ConsumerPaidCampaign(ApplicationContext app,Path out,JsonNode pairedFreeze) throws Exception {
        this.app=app; this.out=out;
        db=app.getBean(JdbcTemplate.class); evidence=app.getBean(DocumentRagEvidence.class);
        catalog=app.getBean(PublicDocumentCatalog.class);
        var freezeFile=DATA.resolve("consumer-paid-preflight-results.json");
        require(FREEZE.equals(digest(freezeFile)),"Previous campaign measurement changed");
        var freeze=read(freezeFile);
        for(var f:freeze.path("digestLF").properties())
            require(f.getValue().asString().equals(digest(DATA.resolve(f.getKey()))),"Frozen inputs changed");
        plan=read(DATA.resolve("consumer-initial-rag-plan.json")).path("cases");
        rubric=read(DATA.resolve("consumer-paid-rubric.json")).path("cases");
        var index=read(out.resolve("index.json"));
        generation=UUID.fromString(index.path("generation").asString());
        var stableCatalog=read(DATA.resolve("consumer-initial-search-results.json")).path("catalog");
        var expected=new HashMap<String,String>();
        for(var member:freeze.path("members")) {
            var loc=stableCatalog.get(member.path("catalogOrdinal").asInt());
            require(loc.get(3).asBoolean(),"Frozen ineligible member");
            expected.put(loc.get(0).asString()+"#"+loc.get(1).asInt()+"-"+loc.get(2).asInt(),member.path("bodySha256").asString());
        }
        var rows=app.getBean(DocumentSearchCorpus.class).read(generation,null,true);
        require(rows.size()==45 && expected.size()==45 && index.path("members").size()==45
                && db.queryForObject("select count(*) from document_search_member where index_id=?",Integer.class,generation)==45,"Corpus size changed");
        for(var frozen:index.path("members")) {
            var m=rows.get(UUID.fromString(frozen.path("chunk").asString()));
            require(m!=null,"Missing index member");
            var p=m.passage();
            String digest=expected.remove(p.url()+"#"+p.start()+"-"+p.end());
            require(p.bodyHash().equals(digest) && frozen.path("bodySha256").asString().equals(digest)
                    && m.usage().toString().equals(frozen.path("usageReview").asString()),"Edition, passage or rights changed");
            var e=evidence.read(new DocumentHybridSearch.Result(generation,List.of(),List.of(),List.of(p),0,0,0)).getFirst();
            require(allowed.put(key(JSON.valueToTree(e.model())),evidence.reference(e))==null,"Ambiguous model passage");
        }
        require(expected.isEmpty() && catalog.current(List.copyOf(allowed.values())),"Rights mismatch");
        meter=new ConsumerCampaignMeter(out,this::checkPassages,pairedFreeze);
        paid=new RagChatTransport(URI.create(ENDPOINT),MODEL,Objects.requireNonNull(System.getenv("CONSUMER_PROVIDER_KEY")));
        var http=GuidanceStudy.field(RagChatTransport.class,"http");
        var builder=((OkHttpClient)http.get(paid)).newBuilder().proxy(Proxy.NO_PROXY).addInterceptor(meter);
        if(ConsumerResumeTimeout.resumed(out)) {
            ConsumerResumeTimeout.configure(builder);
        }
        http.set(paid,builder.build());
        var target=Objects.requireNonNull(AopProxyUtils.getSingletonTarget(app.getBean(GuidanceTurn.class)));
        GuidanceStudy.field(GuidanceTurn.class,"model").set(target,paid);
        var observer=new org.springframework.aop.framework.ProxyFactory(app.getBean(DocumentHybridSearch.class));
        observer.setProxyTargetClass(true);
        observer.addAdvice((org.aopalliance.intercept.MethodInterceptor) call -> {
            long start=System.nanoTime();
            var value=call.proceed();
            if("searchPublic".equals(call.getMethod().getName())) {
                var hits=(DocumentHybridSearch.Result)value;
                require(generation.equals(hits.indexId()),"Generation drift during search");
                if(semanticOnly) require(hits.keyword().isEmpty() && hits.passages().stream()
                        .map(DocumentHybridSearch.Passage::chunkId).toList().equals(hits.semantic().stream().limit(5).toList()),
                        "KURE comparison did not preserve semantic rank");
                meter.record("searches",Map.of("case",meter.question,"phase",meter.phase,
                        "ranked",hits.passages().stream().map(DocumentHybridSearch.Passage::chunkId).toList(),
                        "semantic",hits.semantic(),"fts",hits.keyword(),"kureMs",hits.semanticNanos()/1e6,
                        "ftsMs",hits.keywordNanos()/1e6,"fusionMs",hits.fusionNanos()/1e6,
                        "finishedNs",System.nanoTime(),"elapsedMs",(System.nanoTime()-start)/1e6));
            }
            return value;
        });
        search=(DocumentHybridSearch)observer.getProxy();
        GuidanceStudy.field(GuidanceTurn.class,"search").set(target,search);
    }

    private static JsonNode key(JsonNode passage) {
        ObjectNode k=(ObjectNode)passage.deepCopy();
        k.remove("id"); k.remove("rank"); return k;
    }
    private void checkPassages(JsonNode passages) {
        require(passages.isArray() && !passages.isEmpty() && passages.size()<=5,"Unexpected number of passages");
        var refs=new LinkedHashSet<DocumentRagEvidence.Reference>();
        for(var p:passages) {
            var ref=allowed.get(key(p));
            require(ref!=null && refs.add(ref),"Passage outside frozen approved corpus");
        }
        require(generation.equals(db.queryForObject("select active_id from document_search_pointer where singleton",UUID.class))
                && catalog.current(List.copyOf(refs)),"Generation or permission changed");
    }

    public static void main(String[] args) throws Exception {
        ConsumerRagPreflight.run(args,(ctx,out)-> {
            var checks=Files.createDirectory(out.resolve("local-meter-checks"));
            ConsumerMeterCheck.main(new String[]{checks.toString(),out.resolve("wire-1.json").toString()});
            var campaign=new ConsumerPaidCampaign(ctx,out);
            Files.createFile(out.resolveSibling("consumer-paid-18000-v1.claimed"));
            Files.createFile(out.resolve("campaign-started"));
            campaign.run();
        });
    }

    private void run() throws Exception {
        // Supply the existing admission policy only in this verified, disposable native fixture.
        // The external transport independently reserves each real request against the campaign ceiling.
        require(db.update("update guidance_budget_policy set daily_nano_usd=?,monthly_nano_usd=?,concurrent_turns=1 where singleton and concurrent_turns=0",
                5*HistoricalGuidancePricing.MINI_RESERVE,5*HistoricalGuidancePricing.MINI_RESERVE)==1,"Unexpected fixture policy");
        try {
            for(var c:plan) {
                meter.question++; meter.phase="initial"; meter.original=c.path("question").asString();
                meter.caseCalls=0; meter.caseLimit=c.path("callsMax").asInt();
                if(c.path("verificationOnly").asBoolean(false)) control(c); else session(c);
                if(meter.stopped!=null) break;
            }
        } catch(Exception error) {
            meter.stop("LOCAL_"+error.getClass().getSimpleName());
            throw error;
        } finally {
            SecurityContextHolder.clearContext();
            var s=new LinkedHashMap<String,Object>();
            s.put("generation",generation); s.put("generations",meter.generations); s.put("reviews",meter.reviews);
            s.put("confirmedNanoUsd",meter.confirmed); s.put("reservedUnknownNanoUsd",meter.held);
            s.put("lastCase",meter.question); s.put("stop",meter.stopped);
            Files.writeString(out.resolve("campaign-summary.json"),JSON.writeValueAsString(s),StandardOpenOption.CREATE_NEW);
        }
    }

    private void account() {
        var a=app.getBean(AccountSessionService.class).createSession(AccountProvider.NAVER,UUID.randomUUID().toString(),"격리평가").account();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new AccountPrincipal(a.getId(),AccountProvider.NAVER,"fixture"),null,List.of()));
    }

    private void session(JsonNode c) throws Exception {
        account();
        var sessions=app.getBean(GuidanceSessions.class);
        long start=System.nanoTime();
        var view=sessions.start(UUID.randomUUID(),meter.original,true);
        meter.record("turns",Map.of("case",meter.question,"phase","initial","view",view,"elapsedMs",(System.nanoTime()-start)/1e6));
        require(sessions.view(view.id()).equals(view),"Unstable view");
        if(view.state()==GuidanceSessions.State.CHOOSING && meter.stopped==null) {
            var choices=new ArrayList<GuidanceSessions.Choice>();
            if(c.has("followUp")) {
                // The evaluator reviews the returned question labels independently. Only first presented options are eligible.
                Files.writeString(out.resolve("choices-to-review.json"),JSON.writeValueAsString(view.questions()),StandardOpenOption.CREATE_NEW);
                Path decision=out.resolve("selected-question-ordinals.json");
                long deadline=System.nanoTime()+600_000_000_000L;
                while(!Files.exists(decision) && System.nanoTime()<deadline) Thread.sleep(500);
                var selected=read(decision); require(selected.isArray(),"Invalid evaluator decision");
                var seen=new HashSet<Integer>();
                for(var i:selected) {
                    require(i.isInt() && seen.add(i.asInt()) && i.asInt()>=0 && i.asInt()<view.questions().size(),"Invalid question ordinal");
                    var q=view.questions().get(i.asInt()); choices.add(new GuidanceSessions.Choice(q.id(),q.options().getFirst().id()));
                }
            }
            int n=meter.caseCalls;
            meter.phase=choices.isEmpty()?"skip":"followup";
            start=System.nanoTime();
            view=choices.isEmpty()?sessions.skip(view.id()):sessions.submit(view.id(),choices);
            if(choices.isEmpty()) require(meter.caseCalls==n,"Skip caused a model call");
            meter.record("turns",Map.of("case",meter.question,"phase",meter.phase,"view",view,"elapsedMs",(System.nanoTime()-start)/1e6));
        }
        require(app.getBean(GuidanceAllowance.class).usage().used()==1,"Unexpected charge count");
        var reports=app.getBean(SavedGuidanceReports.class);
        int n=meter.caseCalls;
        if(view.state()==GuidanceSessions.State.READY && view.guide()!=null) {
            var id=reports.save(view.id());
            var saved=reports.read(id);
            require(id.equals(reports.save(view.id())) && reports.list(0).size()==1 && saved.guide().equals(view.guide()),"Save/read mismatch");
            Files.writeString(out.resolve("saved-report-"+meter.question+".json"),JSON.writeValueAsString(saved),StandardOpenOption.CREATE_NEW);
            account();
            try { reports.read(id); throw new IllegalStateException("Unexpected account access"); }
            catch(GuidanceApiException denied) { require(denied.getStatus().value()==404,"Unexpected report status"); }
            meter.record("flows",Map.of("case",meter.question,"saved",true,"duplicateSaveIdempotent",true,"otherAccountDenied",true));
        } else if(view.state()==GuidanceSessions.State.FAILED) {
            try { reports.save(view.id()); throw new IllegalStateException("Unverified result saved"); }
            catch(GuidanceApiException denied) { meter.record("flows",Map.of("case",meter.question,"saved",false,"reason",denied.getCode())); }
        }
        require(meter.caseCalls==n,"Persistence caused an additional call");
    }

    private void control(JsonNode c) throws Exception {
        control(c,rubric.get(meter.question-1).path("required"));
    }

    void control(JsonNode c,JsonNode required) throws Exception {
        if (ConsumerResumeTimeout.restored(out)) {
            replayFrozenControls(List.of("supportedDraft","mutatedDraft"));
            return;
        }
        var hits=search.searchPublic(meter.original);
        require(generation.equals(hits.indexId()),"Control generation changed");
        var input=new LinkedHashMap<String,Object>();
        input.put("question",meter.original); input.put("selections",List.of());
        var offered=DocumentRagService.offer(input,evidence.read(hits),JSON);
        var citations=new LinkedHashSet<Map<String,String>>();
        for(var span:required) {
            boolean found=false;
            for(var e:offered.values()) {
                var source=e.source();
                if(!source.url().endsWith("="+span.get(0).asString())) continue;
                int a=span.get(1).asInt()-source.start(), b=span.get(2).asInt()-source.start();
                if(a<0 || b>source.body().length()) continue;
                citations.add(Map.of("id",e.model().id(),"quote",source.body().substring(a,b))); found=true; break;
            }
            if(!found) { meter.record("controls",Map.of("case",meter.question,"status","REQUIRED_SPAN_MISSING")); return; }
        }
        for(String variant:List.of("supportedDraft","mutatedDraft")) {
            if(!c.has(variant)) continue;
            meter.phase=variant;
            var draft=Map.of("status","FULL","questions",List.of(),"blocks",List.of(Map.of("kind","PARAGRAPH",
                    "text",c.path(variant).asString(),"citations",citations)));
            FinancialGuidance.parse(JSON.valueToTree(draft),offered,true,JSON);
            input.put("draft",draft);
            if(meter.variant!=null && !JSON.valueToTree(input).equals(read(out.resolve("control-"+variant+".json")))) {
                meter.record("controls",Map.of("variant",variant,"status","PRIOR_INPUT_DIFFERENT"));
                continue;
            }
            String prompt=(String)GuidanceStudy.field(GuidanceTurn.class,"REVIEW").get(null);
            var raw=paid.exchange(prompt,input,new RagChatTransport.Observation(),DocumentResponseFormat.guidanceReview(DocumentRagService.Status.FULL));
            var decision=DocumentRagService.result(raw.content());
            meter.record("controls",Map.of("case",meter.question,"variant",variant,"decision",decision));
            if(meter.stopped!=null) return;
        }
    }

    void replayFrozenControls(List<String> variants) throws Exception {
        var members=app.getBean(DocumentSearchCorpus.class).read(generation,null,true);
        String prompt=(String)GuidanceStudy.field(GuidanceTurn.class,"REVIEW").get(null);
        for(String variant : variants) {
            var saved=read(out.resolve("control-"+variant+".json"));
            require(meter.original.equals(saved.path("question").asString()),"Different diagnostic question");
            checkPassages(saved.path("passages"));
            var passages=new ArrayList<DocumentHybridSearch.Passage>();
            for(var p:saved.path("passages")) passages.add(members.get(allowed.get(key(p)).chunk()).passage());
            var basis=new LinkedHashMap<String,Object>();
            basis.put("question",meter.original); basis.put("selections",List.of());
            var offered=DocumentRagService.offer(basis,evidence.read(
                    new DocumentHybridSearch.Result(generation,List.of(),List.of(),passages,0,0,0)),JSON);
            require(JSON.valueToTree(basis).path("passages").equals(saved.path("passages")),"Diagnostic basis mismatch");
            FinancialGuidance.parse(saved.path("draft"),offered,true,JSON);
            var input=new LinkedHashMap<String,Object>();
            saved.properties().forEach(e->input.put(e.getKey(),e.getValue()));
            meter.phase=variant;
            try {
                var status=DocumentRagService.Status.valueOf(saved.at("/draft/status").asString());
                var raw=paid.exchange(prompt,input,new RagChatTransport.Observation(),DocumentResponseFormat.guidanceReview(status));
                require(meter.stopped==null,"Stopped diagnostic");
                meter.record("controls",Map.of("case",meter.question,"variant",variant,"decision",DocumentRagService.result(raw.content())));
            } catch(Exception failed) {
                if (!meter.continueAfterSettledFailure()) throw failed;
            }
        }
    }
}
