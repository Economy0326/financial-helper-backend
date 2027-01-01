package com.financialhelper.retrieval;

import com.financialhelper.account.*;
import com.financialhelper.source.SourceHashing;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;

/** Local native fixture only. Single sequential client, ordinary public API and product permissions. */
public class ConsumerNaturalSearch {
    static final JsonMapper JSON = new JsonMapper();
    static boolean kure;
    static volatile DocumentHybridSearch.Result observed;
    static volatile long searchNanos;
    static Object intercept(Object target, MethodInterceptor advice) {
        var proxy = new ProxyFactory(target);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(advice);
        return proxy.getProxy();
    }
    public static void main(String[] args) throws Exception {
        ConsumerRagPreflight.run(args,ConsumerNaturalSearch::measure);
    }
    static void measure(ApplicationContext ctx, Path out) throws Exception {
        var db = ctx.getBean(JdbcTemplate.class);
        var search = ctx.getBean(DocumentHybridSearch.class);
        var real = ((Advised)search).getTargetSource().getTarget();
        var corpusField = GuidanceStudy.field(DocumentHybridSearch.class,"corpus");
        var corpus = corpusField.get(real);
        // Omitting the keyword branch leaves rank 1/(60+rank), strictly monotonic in KURE rank.
        corpusField.set(real,intercept(corpus,call ->
                kure && call.getMethod().getName().equals("keyword") ? List.of() : call.proceed()));
        var service = ctx.getBean(PublicDocumentSearch.class);
        GuidanceStudy.field(PublicDocumentSearch.class,"hybrid").set(service,intercept(search,call -> {
            long start = System.nanoTime();
            Object value = call.proceed();
            if (value instanceof DocumentHybridSearch.Result r) {
                observed=r;
                searchNanos=System.nanoTime()-start;
            }
            return value;
        }));
        var evidence = ctx.getBean(DocumentRagEvidence.class);
        var catalog = ctx.getBean(PublicDocumentCatalog.class);
        var client = HttpClient.newHttpClient();
        var base = URI.create("http://127.0.0.1:"+ctx.getEnvironment().getRequiredProperty("local.server.port")+"/api/v1/");
        var csrf = client.send(HttpRequest.newBuilder(base.resolve("session")).GET().build(),
                HttpResponse.BodyHandlers.discarding()).headers().firstValue("X-XSRF-TOKEN").orElseThrow();
        var account = ctx.getBean(AccountSessionService.class).createSession(AccountProvider.NAVER,UUID.randomUUID().toString(),"격리검색");
        var cookie = ctx.getBean(AccountProperties.class).cookieName()+"="+account.rawToken();
        var generation = db.queryForObject("select active_id from document_search_pointer where singleton",UUID.class);
        var queries = JSON.readTree(Files.readAllBytes(Path.of("scripts/evaluation/consumer-natural-queries.json")));
        var journal = out.resolve("natural-results.jsonl");
        for (int pass=0;pass<2;pass++) {
            int i=0;
            for (var q:queries) {
                String question=q.path("question").asString();
                for (int arm=0;arm<2;arm++) {
                    kure=(i+arm+pass)%2==0;
                    boolean logged=(i+pass)%2==0;
                    var request=HttpRequest.newBuilder(base.resolve("official-documents/search"))
                            .header("Cookie","XSRF-TOKEN="+csrf+(logged?"; "+cookie:""))
                            .header("X-XSRF-TOKEN",csrf).header("Content-Type","application/json")
                            .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(Map.of("question",question)))).build();
                    observed=null;
                    long start=System.nanoTime();
                    var response=client.send(request,HttpResponse.BodyHandlers.ofByteArray());
                    long elapsed=System.nanoTime()-start;
                    if(response.statusCode()==429) {
                        Thread.sleep(61000);
                        arm--;
                        continue;
                    }
                    var r=observed;
                    if(response.statusCode()!=200 || r==null || !generation.equals(r.indexId())) throw new IllegalStateException("Search HTTP "+response.statusCode()+" or generation mismatch");
                    var ids=r.passages().stream().map(DocumentHybridSearch.Passage::chunkId).toList();
                    if(kure && !ids.equals(r.semantic().stream().limit(5).toList())) throw new IllegalStateException("Single branch ranks differ");
                    Map<String,Object> input=new LinkedHashMap<>();
                    input.put("question",question);
                    input.put("selections",List.of());
                    var refs=DocumentRagService.offer(input,evidence.read(r),JSON).values().stream().map(evidence::reference).toList();
                    if(!catalog.current(refs)) throw new IllegalStateException("Eligibility changed");
                    Map<String,Object> row=new LinkedHashMap<>();
                    row.put("id",q.path("id").asString()); row.put("pass",pass); row.put("arm",kure?"KURE":"RRF");
                    row.put("loggedIn",logged); row.put("internalNs",searchNanos); row.put("apiNs",elapsed);
                    row.put("semantic",r.semantic()); row.put("keyword",r.keyword()); row.put("top",ids);
                    row.put("offered",refs.stream().map(DocumentRagEvidence.Reference::chunk).toList());
                    row.put("inputSha256",SourceHashing.sha256(JSON.writeValueAsBytes(input)));
                    row.put("hits",JSON.readTree(response.body()));
                    Files.writeString(journal,JSON.writeValueAsString(row)+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);
                }
                i++;
            }
        }
        System.out.println("VERIFIED natural search API completed both arms twice");
    }
}
