package com.financialhelper.retrieval;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static com.financialhelper.retrieval.DocumentRagLoopback.*;
import static com.financialhelper.retrieval.GuidanceApiScenario.Q;

/** Runs only inside the native disposable cluster, with synthetic accounts and a loopback peer. */
final class GuidanceLoadScenario {
    private final ApplicationContext app;
    private final GuidanceApiScenario api;
    private final DocumentRagLoopback peer;
    private final JdbcTemplate db;
    private final HikariDataSource pool;
    private final Map<String,List<Double>> times=new ConcurrentSkipListMap<>();
    private final Map<String,Object> report=new LinkedHashMap<>();
    private final List<Integer> duringModel=Collections.synchronizedList(new ArrayList<>());
    private final List<Integer> idleTransactions=Collections.synchronizedList(new ArrayList<>());
    private final Map<String,Integer> peaks=new ConcurrentHashMap<>();

    GuidanceLoadScenario(ApplicationContext app, GuidanceApiScenario api, DocumentRagLoopback peer) {
        this.app=app; this.api=api; this.peer=peer;
        db=app.getBean(JdbcTemplate.class); pool=app.getBean(HikariDataSource.class);
    }

    private void observe(String label,long nanos) {
        times.computeIfAbsent(label,k->Collections.synchronizedList(new ArrayList<>())).add(nanos/1e6);
    }
    private GuidanceApiScenario.Reply timed(String label,GuidanceApiScenario.User user,String path,Object body) throws Exception {
        long start=System.nanoTime();
        var reply=api.call(user,path,body);
        observe(label+"-"+reply.code(),System.nanoTime()-start);
        return reply;
    }

    void run() throws Exception {
        var dir=Path.of(System.getenv("VERIFY_REPORT")).getParent();
        var hybrid=app.getBean(DocumentHybridSearch.class);
        var reader=app.getBean(DocumentRagEvidence.class);
        var workers=PublicDocumentSearch.class.getDeclaredField("workers");
        workers.setAccessible(true);
        var publicPool=(ThreadPoolExecutor)workers.get(app.getBean(PublicDocumentSearch.class));
        var hikari=pool.getHikariPoolMXBean();
        var first=hybrid.searchPublic(Q);
        check(!first.passages().isEmpty(),"warmup");
        report.put("corpus",db.queryForMap("select count(distinct c.source_document_id) documents,count(*) chunks from document_search_member m join source_chunk c on c.id=m.chunk_id join document_search_pointer p on p.active_id=m.index_id"));
        report.put("pool",List.of(pool.getMaximumPoolSize(),pool.getMinimumIdle(),pool.getConnectionTimeout()));
        var memberIds=db.queryForList("select chunk_id from document_search_member where index_id=?",UUID.class,first.indexId());
        report.put("plan",db.query("""
            explain (analyze,buffers) select chunk_id from document_search_member,to_tsquery('simple',?) q
            where index_id=? and chunk_id=any(?) and keywords @@ q order by ts_rank(keywords,q) desc,chunk_id limit ?
            """, ps -> {
                ps.setString(1,DocumentSearchCorpus.prefixOr(Q)); ps.setObject(2,first.indexId());
                ps.setArray(3,ps.getConnection().createArrayOf("uuid",memberIds.toArray())); ps.setInt(4,100);
            }, (row,i)->row.getString(1)));
        Files.createFile(dir.resolve("sampling"));
        try(var sampler=Executors.newSingleThreadScheduledExecutor()){
            var task=sampler.scheduleAtFixedRate(()->{
                peaks.merge("activeConnections",hikari.getActiveConnections(),Math::max);
                peaks.merge("waitingConnections",hikari.getThreadsAwaitingConnection(),Math::max);
                peaks.merge("activeSearchWorkers",publicPool.getActiveCount(),Math::max);
                peaks.merge("queuedSearches",publicPool.getQueue().size(),Math::max);
            },0,50,TimeUnit.MILLISECONDS);
            for(int i=0;i<6;i++){
                long acquire=System.nanoTime();
                try(var connection=pool.getConnection()){
                    observe("poolAcquireIdle",System.nanoTime()-acquire);
                }
                var hit=hybrid.searchPublic(Q);
                observe("KURE",hit.semanticNanos()); observe("FTS",hit.keywordNanos()); observe("RRF",hit.fusionNanos());
                long start=System.nanoTime(); reader.read(hit); observe("eligibleEvidenceRead",System.nanoTime()-start);
            }
            for(int width:List.of(1,2,4,8)) searches(width);
            turns();
            // Time the same product retrieval and evidence-offer code with the submitted selection.
            // These extra reads are measured independently from the HTTP follow-up above.
            var submitted=peer.requests.stream().filter(i->!i.has("draft") && !i.path("selections").isEmpty())
                    .findFirst().orElseThrow();
            var choice=submitted.path("selections").get(0);
            String followQuery=Q+"\n"+choice.get("prompt").asString()+" "+choice.get("label").asString();
            for(int i=0;i<3;i++){
                var result=hybrid.searchPublic(followQuery);
                observe("followProbeKURE",result.semanticNanos()); observe("followProbeFTS",result.keywordNanos());
                observe("followProbeRRF",result.fusionNanos());
                var payload=new LinkedHashMap<String,Object>();
                payload.put("question",Q); payload.put("selections",submitted.get("selections"));
                long begin=System.nanoTime();
                check(!DocumentRagService.offer(payload,reader.read(result),JSON).isEmpty(),"follow-up context");
                observe("followProbeEvidenceOffer",System.nanoTime()-begin);
            }
            report.put("milliseconds",times);
            report.put("peaks",peaks);
            report.put("modelWaitActiveConnections",duringModel);
            Files.write(dir.resolve("load-partial.json"),JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(report));
            report.put("lostResponse",GuidanceDisconnectScenario.run(api,peer,db));
            verifyUnknownAndBudget();
            Thread.sleep(500);
            task.cancel(false);
            report.put("after",List.of(hikari.getActiveConnections(),hikari.getThreadsAwaitingConnection(),publicPool.getActiveCount(),publicPool.getQueue().size()));
        }
        report.put("modelWaitActiveConnections",duringModel);
        report.put("idleInTransactionAtModel",idleTransactions);
        report.put("peaks",peaks); report.put("milliseconds",times);
        Files.write(dir.resolve("load.json"),JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(report));
        System.out.println("VERIFIED mixed-model load, single-use slots, recovery and save");
    }

    private void searches(int width) throws Exception {
        long begin=System.nanoTime();
        int success=0,busy=0;
        try(var executor=Executors.newFixedThreadPool(width)){
            for(int round=0;round<3;round++){
                var gate=new CountDownLatch(1);
                var batch=new ArrayList<Future<Integer>>();
                for(int j=0;j<width;j++)batch.add(executor.submit(()->{
                    gate.await();return timed("public-"+width,null,"official-documents/search",Map.of("question",Q)).code();
                }));
                gate.countDown();
                for(var item:batch){int status=item.get();if(status==200)success++;else if(status==429)busy++;else throw new AssertionError(status);}
            }
        }
        report.put("public-"+width,Map.of("success",success,"busy",busy,"wallSeconds",(System.nanoTime()-begin)/1e9));
    }

    private void verifyUnknownAndBudget() throws Exception {
        var account=api.user();
        var start=GuidanceApiScenario.start(UUID.randomUUID());
        // The product read timeout is 10 seconds. Deliver a well-formed generation too late.
        peer.respond(input->new DocumentRagLoopback.LateReply(GuidanceSessionScenario.reply(input,1),11_500));
        db.update("update guidance_budget_policy set daily_nano_usd=154200000 where singleton");
        check(api.call(account,"guidance",start).code()==503 && api.used(account)==0,"no partial session admission");
        peer.calls(0);
        db.update("update guidance_budget_policy set daily_nano_usd=100000000000 where singleton");
        var failed=timed("lostProviderUsage",account,"guidance",start);
        check("FAILED".equals(failed.body().path("state").asString("")),"unknown provider cost fails closed");
        Thread.sleep(2000); // let the peer attempt delivery before checking the durable state
        var session=UUID.fromString(failed.body().get("id").asString());
        check(db.queryForObject("""
                select count(*) from guidance_call_budget where session_id=? and slot=1
                and sent_at is not null and cost_nano_usd is null and reserved_nano_usd=5277000000
                """,Integer.class,session)==1,"unknown flagship dispatch retains full hold");
        check(db.queryForObject("select count(*) from guidance_reserved_call where session_id=?",Integer.class,session)==0,
                "unused slots released after failure");
        check(api.call(account,"guidance",start).body().equals(failed.body()) && api.used(account)==1,"failed key replays without charge");
        peer.calls(1);
        report.put("unknownGenerationReserveNanoUsd",5277000000L);
    }

    private void turns() throws Exception {
        // The provisional daily/monthly capacity exists only in this disposable DB.
        db.update("update guidance_budget_policy set concurrent_turns=2 where singleton");
        peer.fixtureUsage(Map.of("prompt_tokens",100,"completion_tokens",20,"prompt_tokens_details",Map.of("cached_tokens",20),
                "completion_tokens_details",Map.of("reasoning_tokens",8)));
        peer.respond(input->{
            boolean review=input.has("draft");
            long start=System.nanoTime();
            try {Thread.sleep(review ? 2400 : 8840);} catch(InterruptedException e){throw new IllegalStateException(e);}
            duringModel.add(pool.getHikariPoolMXBean().getActiveConnections());
            idleTransactions.add(db.queryForObject("""
                    select count(*) from pg_stat_activity where datname=current_database()
                    and pid<>pg_backend_pid() and state like 'idle in transaction%'
                    """,Integer.class));
            observe(review?"loopback-review":"loopback-generate",System.nanoTime()-start);
            return GuidanceSessionScenario.reply(input,input.path("selections").isEmpty()?1:0);
        });
        for(int width:List.of(1,2,4)){
            var accounts=new ArrayList<GuidanceApiScenario.User>();
            for(int j=0;j<width;j++)accounts.add(api.user());
            long begin=System.nanoTime();
            try(var executor=Executors.newFixedThreadPool(width)){
                var tasks=new ArrayList<Future<Integer>>();
                var gate=new CountDownLatch(1);
                for(var account:accounts)tasks.add(executor.submit(()->{
                    gate.await(); UUID key=UUID.randomUUID();
                    var initial=timed("initial-"+width,account,"guidance",GuidanceApiScenario.start(key));
                    if(initial.code()==503){check(api.used(account)==0,"admission rollback");return 0;}
                    check(initial.body().path("state").asString("").equals("CHOOSING"),"valid initial");
                    var id=initial.body().get("id").asString();
                    var q=initial.body().get("questions").get(0);
                    var choice=Map.of("questionId",q.get("id").asString(),"optionId",q.at("/options/0/id").asString());
                    String path="guidance/"+id;
                    var follow=timed("follow-"+width,account,path+"/answers",Map.of("choices",List.of(choice)));
                    check(follow.body().path("state").asString("").equals("READY"),"valid follow");
                    check(timed("lookup",account,"guidance/start-status",Map.of("startKey",key)).code()==200,"lookup");
                    check(timed("state",account,path,null).code()==200,"state");
                    check(timed("save",account,path+"/report",Map.of()).code()==200,"save");
                    check(timed("saved-read",account,"guidance/reports/"+id,null).code()==200,"saved read");
                    check(api.used(account)==1,"one charge");
                    var costs=db.queryForList("select cost_nano_usd from guidance_call_budget where session_id=? order by slot",Long.class,UUID.fromString(id));
                    check(costs.equals(List.of(505000L,151500L,505000L,151500L)),"separate generation and review settlement");
                    return 1;
                }));
                gate.countDown();int ok=0;for(var task:tasks)ok+=task.get();
                report.put("turns-"+width,Map.of("success",ok,"busy",width-ok,"wallSeconds",(System.nanoTime()-begin)/1e9));
                if (width==1) check(duringModel.stream().allMatch(n->n==0),
                        "uncontended external requests must release their DB connection");
            }
        }
    }
}
