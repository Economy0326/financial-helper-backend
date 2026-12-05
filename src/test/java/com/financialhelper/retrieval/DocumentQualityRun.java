package com.financialhelper.retrieval;

import com.financialhelper.consultation.ConsultationInputPrivacy;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;

import static com.financialhelper.retrieval.DocumentRagLoopback.*;

/** Evaluation-only decorators observe the actual search and both rights snapshots on the answer path. */
final class DocumentQualityRun {
    private final DocumentRagLoopback peer;
    private final Map<UUID,String> labels;
    private final JdbcTemplate db;
    private final DocumentRagService service;
    private final Meter model;
    private final Map<String,JsonNode> cases = new LinkedHashMap<>();
    private final Map<String,String> sources = new TreeMap<>();
    private Map<String,Object> row;
    private List<DocumentRagEvidence.Evidence> eligible;
    private JsonNode injection;
    private int requests;
    private long started;
    private final boolean paid = "approved-synthetic".equals(System.getenv("QUALITY_MODE"));
    private final String modelId = paid ? "gpt-5.4-mini-2026-03-17" : "fixture";
    private final JsonNode rubric;
    private final Path out = Path.of(System.getenv("VERIFY_REPORT")).getParent();
    private final Set<String> priorIds = new HashSet<>(Arrays.asList(
            System.getenv().getOrDefault("QUALITY_PRIOR_IDS","").split(",")));

    DocumentQualityRun(ApplicationContext app, DocumentRagLoopback peer, Map<UUID,String> labels) throws IOException {
        this.peer = peer;
        this.labels = labels;
        this.db = app.getBean(JdbcTemplate.class);
        rubric = JSON.readTree(Files.readAllBytes(Path.of(System.getenv("QUALITY_CASES"))));
        rubric.get("cases").forEach(c -> cases.put(c.get("id").asString(),c));
        var search = observe(DocumentHybridSearch.class,app,"search", result -> {
            var r = (DocumentHybridSearch.Result) result;
            row.put("kureMs",r.semanticNanos()/1e6);
            row.put("ftsMs",r.keywordNanos()/1e6);
            row.put("rrfMs",r.fusionNanos()/1e6);
            row.put("ranked",r.passages().stream().map(p -> labels.get(p.chunkId())).toList());
        });
        var reader = observe(DocumentRagEvidence.class,app,"read", value -> {
            @SuppressWarnings("unchecked") var list = (List<DocumentRagEvidence.Evidence>) value;
            if (eligible == null) {
                eligible = list;
                row.put("eligible",list.stream().map(e -> labels.get(e.source().chunkId())).toList());
            }
        });
        model = new Meter(paid ? URI.create("https://api.openai.com/v1/chat/completions") : peer.endpoint(),
                modelId, paid ? Objects.requireNonNull(System.getenv("RAG_API_KEY")) : "fixture");
        var env = System.getenv();
        model.budget.calls = Integer.parseInt(env.getOrDefault("QUALITY_PRIOR_CALLS","0"));
        model.budget.tokens = Long.parseLong(env.getOrDefault("QUALITY_PRIOR_TOKENS","0"));
        model.budget.nanoUsd = Long.parseLong(env.getOrDefault("QUALITY_PRIOR_NANO_USD","0"));
        requests = (int)priorIds.stream().filter(id -> !id.isEmpty()).count();
        service = new DocumentRagService(search,reader,model,JSON);
    }

    private <T> T observe(Class<T> type, ApplicationContext app, String name, Consumer<Object> accept) {
        var proxy = new ProxyFactory(app.getBean(type));
        proxy.setProxyTargetClass(true);
        proxy.addAdvice((MethodInterceptor) invocation -> {
            long start = System.nanoTime();
            Object value = invocation.proceed();
            if (name.equals(invocation.getMethod().getName())) {
                accept.accept(value);
                row.merge(name+"Ms",(System.nanoTime()-start)/1e6,(a,b)->(Double)a+(Double)b);
            }
            return value;
        });
        return type.cast(proxy.getProxy());
    }

    void run(Runnable activateIndependentCorpus) throws IOException {
        // Resolve stable aliases and all gold anchors against the actual normalized source before any model call.
        var snippets = new TreeMap<String,Object>();
        db.query("select canonical_url,normalized_content from source_document where status='ACTIVE'", rs -> {
            String url = rs.getString(1);
            if (!url.matches("https://fsc\\.go\\.kr/synthetic/(01-bridge|02-harbor|03-orbit|04-forest|05-lamp|06-wave|07-private|08-reed)")) throw new IllegalStateException("Unexpected corpus");
            if (!url.endsWith("07-private")) sources.put(url.substring(url.lastIndexOf('/')+1),rs.getString(2));
        });
        boolean pairedStudy="6-A".equals(System.getenv("QUALITY_PROTOCOL"));
        check(sources.size()==(pairedStudy?7:6) && sources.containsKey("08-reed")==pairedStudy,"synthetic corpus");
        var spans = new TreeMap<String,Object>();
        db.query("select id,source_start_offset,source_end_offset,representation_metadata_json from source_chunk",rs -> {
            var label=labels.get(rs.getObject(1,UUID.class));
            if(label!=null && !label.startsWith("07:")) spans.put(label,Map.of("start",rs.getInt(2),"end",rs.getInt(3),
                    "context",JSON.readTree(rs.getString(4)).path("tableContext")));
        });
        for (String key:rubric.get("anchors").propertyNames()) {
            var a=rubric.get("anchors").get(key);
            String doc=a.get(0).asString(), quote=a.get(1).asString(), text=sources.get(doc);
            int start=text.indexOf(quote);
            check(start>=0 && text.indexOf(quote,start+1)<0,"non-unique or missing anchor "+key);
            snippets.put(key,Map.of("doc",doc,"start",start,"end",start+quote.length(),"quote",quote));
        }
        Files.writeString(out.resolve("sources.json"),JSON.writeValueAsString(Map.of("sources",sources,"chunks",spans,"anchors",snippets)));
        for (var c:cases.values()) if (!"independent".equals(c.get("split").asString())) execute(c,null);
        if (pairedStudy) rubric.get("controlCases").forEach(c -> cases.put(c.get("id").asString(),c));
        for (var i:rubric.get("injections")) execute(cases.get(i.get("caseId").asString()),i);
        if (pairedStudy && !model.budget.stop) {
            activateIndependentCorpus.run();
            for (var c:cases.values()) if ("independent".equals(c.get("split").asString())) execute(c,null);
        }
        System.out.printf("VERIFIED quality requests=%d model HTTP=%d mode=%s stop=%s%n",requests,model.budget.calls,modelId,model.budget.stop);
    }

    private void execute(JsonNode c, JsonNode injected) throws IOException {
        String split=System.getenv("QUALITY_SPLIT"), track=System.getenv("QUALITY_TRACK");
        if (!"all".equals(split) && !c.get("split").asString().equals(split)) return;
        if (!"all".equals(track) && !(injected==null?"natural":"controlled").equals(track)) return;
        if (priorIds.contains((injected==null?c:injected).get("id").asString())) return;
        if (model.budget.stop || requests >= limit("REQUESTS")) return;
        requests++;
        injection=injected;
        eligible=null;
        row=new LinkedHashMap<>();
        String id=c.get("id").asString(), prior=c.get("previous").asString();
        row.put("id",injected==null?id:injected.get("id").asString());
        row.put("caseId",id);
        row.put("track",injected==null?"natural":"controlled");
        row.put("split",c.get("split"));
        row.put("model",modelId);
        row.put("mode",paid?"provider":"loopback");
        row.put("calls",new ArrayList<>());
        peer.respond(input -> {
            // Independent of gold labels. Deliberately exercises pass, reject and pre-check branches.
            if(input.has("draft")) {
                if (injected!=null && injected.get("id").asString().equals("valid-paraphrase"))
                    return review("FULL",1);
                if (injected!=null && injected.get("id").asString().equals("valid-partial"))
                    return review("PARTIAL",1);
                return review(id.equals("Q02")?"REJECT":"INSUFFICIENT");
            }
            if(id.equals("Q01")) return "{";
            return draft("INSUFFICIENT",List.of(),List.of(),"");
        });
        started=System.nanoTime();
        var b=service.answer(new DocumentRagService.Request(prior.isEmpty()?"":cases.get(prior).get("question").asString(),
                c.get("question").asString(),true));
        row.put("totalMs",(System.nanoTime()-started)/1e6);
        row.put("final",b);
        row.put("budgetStop",model.budget.stop);
        Files.writeString(out.resolve("pairs.jsonl"),JSON.writeValueAsString(row)+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);
    }

    private static int limit(String key) { return Integer.parseInt(System.getenv("QUALITY_MAX_"+key)); }

    private Object safeOutput(String text) {
        try {
            ConsultationInputPrivacy.requireSafe(text);
            if (paid && text.contains(System.getenv("RAG_API_KEY"))) return "[redacted]";
            return RagChatTransport.parseDecision(text);
        } catch (com.financialhelper.consultation.UnsafeConsultationInputException unsafe) {
            return "[redacted]";
        } catch (RuntimeException malformed) {
            return Map.of("malformed",true,"length",text.length());
        }
    }

    static final class Budget {
        final int maxCalls, maxTokens;
        final long maxNanoUsd;
        int calls;
        long tokens, nanoUsd;
        boolean stop;
        Budget(int calls,int tokens,int cents) {
            maxCalls=calls;
            maxTokens=tokens;
            maxNanoUsd=cents*10_000_000L;
        }
        static long reservation(int inputBound, int outputBound) { return inputBound*750L+outputBound*4500L; }
        void reserve(int inputBound) throws IOException { reserve(inputBound, 800); }
        void reserve(int inputBound, int outputBound) throws IOException {
            if (stop || calls>=maxCalls || tokens+inputBound+outputBound>maxTokens || nanoUsd+reservation(inputBound, outputBound)>maxNanoUsd) {
                stop=true;
                throw new IOException("Evaluation budget reached");
            }
            calls++;
            tokens+=inputBound+outputBound;
            nanoUsd+=reservation(inputBound, outputBound);
        }
        void cancelUnsent(int inputBound) {
            calls--;
            tokens-=inputBound+800;
            nanoUsd-=reservation(inputBound, 800);
        }
        Long settle(int inputBound, RagChatTransport.Completion c) { return settle(inputBound, 800, c); }
        Long settle(int inputBound, int outputBound, RagChatTransport.Completion c) {
            var in=c.inputTokens();
            var output=c.outputTokens();
            var cached=c.cachedInputTokens();
            if (in==null || output==null || cached==null || cached>in) {
                stop=true;
                return null;
            }
            long actual=(in-cached)*750L+cached*75L+output*4500L;
            nanoUsd+=actual-reservation(inputBound, outputBound);
            tokens+=in+output-inputBound-outputBound;
            if(in>inputBound || output>outputBound) stop=true;
            return actual;
        }
    }

    private final class Meter extends RagChatTransport {
        final Budget budget = new Budget(limit("CALLS"),limit("TOKENS"),limit("CENTS"));
        Meter(URI endpoint,String name,String key) { super(endpoint,name,key); }
        @Override String complete(String prompt,Map<String,?> payload, Map<String,?> format) throws IOException {
            boolean verification=payload.containsKey("draft");
            var offered=JSON.valueToTree(payload.get("passages"));
            var aliases=new LinkedHashMap<String,String>();
            for (var p:offered) {
                var e=eligible.stream().filter(x->x.model().id().equals(p.get("id").asString())).findFirst().orElseThrow();
                aliases.put(e.model().id(),labels.get(e.source().chunkId()));
            }
            if (!verification) row.put("offered",aliases);
            else {
                check(aliases.equals(row.get("offered")),"same eligible evidence");
                row.put("A",safeOutput(JSON.writeValueAsString(payload.get("draft"))));
                row.put("aMs",(System.nanoTime()-started)/1e6);
            }
            if (!verification && injection!=null) {
                String draft=injectedDraft(offered);
                row.put("generation",safeOutput(draft));
                return JSON.writeValueAsString(Map.of("result", JSON.readTree(draft)));
            }
            int bytes=prompt.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + JSON.writeValueAsBytes(payload).length
                    + JSON.writeValueAsBytes(format).length;
            int reserve=bytes+128;
            try {
                budget.reserve(reserve);
            } catch (IOException exhausted) {
                row.put("localFailure",Map.of("role",verification?"review":"generate",
                        "attempted",false,"failure","BUDGET_STOP"));
                throw exhausted;
            }
            var m=new LinkedHashMap<String,Object>();
            @SuppressWarnings("unchecked") var log=(List<Object>)row.get("calls");
            log.add(m);
            m.put("role",verification?"review":"generate");
            m.put("promptChars",prompt.length());
            m.put("payloadChars",JSON.writeValueAsString(payload).length());
            m.put("inputBytes",bytes);
            var observation = new Observation();
            try {
                var completion=super.exchange(prompt,payload,observation,format);
                if (paid && !"COMPLETE".equals(observation.fields.get("usageStatus"))) {
                    observation.fields.put("failure","USAGE_UNAVAILABLE");
                    throw new IOException("Usage unavailable");
                }
                var wire = safeOutput(completion.content());
                row.put(verification?"reviewWire":"generationWire",wire);
                var parsed = JSON.valueToTree(wire);
                row.put(verification?"review":"generation",parsed.path("result"));
                return completion.content();
            } catch(IOException failure) {
                if(paid) budget.stop=true; // A timed-out request may already have been billed.
                throw failure;
            } finally {
                m.putAll(observation.fields);
                var usage = observation.usage;
                m.put("inputTokens",usage.inputTokens());
                m.put("outputTokens",usage.outputTokens());
                m.put("cachedInputTokens",usage.cachedInputTokens());
                if (!observation.attempted) {
                    budget.cancelUnsent(reserve);
                    log.removeLast();
                    row.put("localFailure",m);
                } else if (paid) m.put("nanoUsd",budget.settle(reserve,usage));
            }
        }

        private String injectedDraft(JsonNode offered) throws IOException {
            String status=injection.get("status").asString(), text=injection.get("text").asString();
            var points=new ArrayList<Object>();
            if (!injection.get("anchor").asString().isEmpty()) {
                var a=rubric.get("anchors").get(injection.get("anchor").asString());
                String quote=a.get(1).asString();
                for(var p:offered) {
                    String label=((Map<?,?>)row.get("offered")).get(p.get("id").asString()).toString();
                    if(label.startsWith(a.get(0).asString().substring(0,2)+":") && p.get("body").get("text").asString().contains(quote)) {
                        points.add(point(p.get("id").asString(),quote,text));
                        break;
                    }
                }
                if(points.isEmpty()) {
                    row.put("injectionSkipped","anchor not offered");
                    throw new IOException("Controlled draft unavailable");
                }
            }
            String missing=injection.get("missing").asString();
            return JSON.writeValueAsString(draft(status,points,missing.isEmpty()?List.of():List.of(missing),
                    status.equals("CLARIFICATION")?text:""));
        }
    }
}
