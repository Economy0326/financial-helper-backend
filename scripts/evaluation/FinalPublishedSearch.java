package com.financialhelper.retrieval;

import com.financialhelper.source.SourceChunkingProperties;
import com.financialhelper.source.SourceUrlPolicy;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;

/** Read-only retrieval benchmark on the isolated Compose restore. No generation or input counting. */
public class FinalPublishedSearch {
    public static void main(String[] args) throws Exception {
        var json = new JsonMapper();
        var dir = Path.of("scripts/evaluation");
        var freeze = json.readTree(Files.readAllBytes(dir.resolve("final-13-evaluation.json")));
        boolean finalRun=Arrays.equals(args,new String[]{"--final-product"});
        if (!finalRun && args.length!=0) throw new IllegalArgumentException("Unknown benchmark target");
        var ds = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:"+
                (finalRun?"15485/fh_final13_product_free":"15483/fh_final13_published")+"?options=-c%20default_transaction_read_only%3Don",
                finalRun?Objects.requireNonNull(System.getenv("FH_VERIFY_USER")):"fh_verify", Objects.requireNonNull(System.getenv("FH_VERIFY_PASSWORD")));
        var db = new JdbcTemplate(ds);
        var generation = UUID.fromString(freeze.path("generation").asString());
        if (!generation.equals(db.queryForObject("select active_id from document_search_pointer where singleton",UUID.class)))
            throw new IllegalStateException("Unexpected restored generation");
        var env = new StandardEnvironment();
        new YamlPropertySourceLoader().load("app",new ClassPathResource("application.yml"))
                .forEach(p -> env.getPropertySources().addLast(p));
        var binder = Binder.get(env);
        var model = binder.bind("app.retrieval.kure",KureRuntimeProperties.class).get();
        if (!(finalRun?"http://127.0.0.1:18093":"http://127.0.0.1:18091").equals(model.endpoint().toString())) throw new IllegalStateException("Unexpected runtime");
        var chunks = binder.bind("app.retrieval.chunking",SourceChunkingProperties.class).get();
        var corpus = new DocumentSearchCorpus(db,json,new SourceUrlPolicy(),chunks);
        var runtime = new KureRuntimeHttpClient(model,json);
        var search = new DocumentHybridSearch(corpus,db,runtime,model,runtime,chunks,null,json,new DataSourceTransactionManager(ds),null);
        var reader = new DocumentRagEvidence(db,corpus,json);
        var client = HttpClient.newHttpClient();
        var api = URI.create(finalRun?"http://127.0.0.1:18185/api/v1/":"http://127.0.0.1:18080/api/v1/");
        var members=corpus.read(generation,null,true);
        if(members.size()!=44) throw new IllegalStateException("Unexpected eligible corpus");
        var token = client.send(HttpRequest.newBuilder(api.resolve("session")).build(),HttpResponse.BodyHandlers.discarding())
                .headers().firstValue("X-XSRF-TOKEN").orElseThrow();
        var journal = Path.of(Objects.requireNonNull(System.getenv("FH_SEARCH_JOURNAL")));
        Files.createFile(journal);
        for (int pass=1; pass<=2; pass++) {
            for (var item : freeze.path("cases")) {
                var question = item.path("question").asString();
                var row = new LinkedHashMap<String,Object>();
                row.put("id",item.path("id").asString());
                row.put("pass",pass);
                long start=System.nanoTime();
                var result=search.searchPublic(question);
                row.put("hybridMs",(System.nanoTime()-start)/1e6);
                if (!generation.equals(result.indexId())) throw new IllegalStateException("Generation changed");
                row.put("top",result.passages().stream().map(s -> List.of(s.url(),s.start(),s.end(),s.bodyHash())).toList());
                var input=new LinkedHashMap<String,Object>();
                if(finalRun) input.put("consultationDate",java.time.LocalDate.now(GuidanceAllowance.SEOUL).toString());
                input.put("question",question);
                input.put("selections",List.of());
                var offered=GuidanceContract.offer(input,reader.read(result),json);
                if (!reader.current(offered.values().stream().map(reader::reference).toList())) throw new IllegalStateException("Stale evidence");
                row.put("offered",offered.values().stream().map(v -> List.of(v.source().url(),v.model().body().start(),
                        v.model().body().start()+v.model().body().text().length())).toList());
                if (pass==1) {
                    if(finalRun && item.path("multiEdition").asBoolean()) {
                        // Offline diagnosis only. Neither required spans nor labels enter search or generation.
                        var documentRanks=new ArrayList<Object>();
                        var allRanks=ReciprocalRankFusion.fuse(ranked(result.semantic(),ReciprocalRankFusion.Branch.SEMANTIC),
                                ranked(result.keyword(),ReciprocalRankFusion.Branch.KEYWORD),members.size())
                                .stream().map(ReciprocalRankFusion.FusedHit::sourceChunkId).toList();
                        for(var span:item.path("required")) {
                            for(var member:members.values()) {
                                var p=member.passage();
                                if(p.url().endsWith("="+span.get(0).asString()) && p.start()<=span.get(1).asInt() && span.get(2).asInt()<=p.end()) {
                                    documentRanks.add(List.of(p.url(),p.start(),p.end(),result.semantic().indexOf(p.chunkId())+1,
                                            result.keyword().indexOf(p.chunkId())+1,allRanks.indexOf(p.chunkId())+1));
                                }
                            }
                        }
                        row.put("requiredBranchRanks",documentRanks);
                    }
                    var req=HttpRequest.newBuilder(api.resolve("official-documents/search"))
                            .header("Cookie","XSRF-TOKEN="+token).header("X-XSRF-TOKEN",token).header("Content-Type","application/json")
                            .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(Map.of("question",question)))).build();
                    start=System.nanoTime();
                    var response=client.send(req,HttpResponse.BodyHandlers.ofByteArray());
                    row.put("httpMs",(System.nanoTime()-start)/1e6);
                    row.put("status",response.statusCode());
                    if(response.statusCode()==200) row.put("publicUrls",json.readTree(response.body()).valueStream()
                            .map(hit -> hit.at("/document/url").asString()).toList());
                }
                Files.writeString(journal,json.writeValueAsString(row)+"\n",StandardOpenOption.APPEND);
            }
        }
    }

    private static List<ReciprocalRankFusion.RankedHit> ranked(List<UUID> ids, ReciprocalRankFusion.Branch branch) {
        return java.util.stream.IntStream.range(0,ids.size())
                .mapToObj(i->new ReciprocalRankFusion.RankedHit(ids.get(i),i+1,0,branch)).toList();
    }
}
