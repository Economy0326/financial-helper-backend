package com.financialhelper.retrieval;

import com.financialhelper.FinancialHelperBackendApplication;
import com.financialhelper.account.*;
import com.financialhelper.source.SourceHashing;
import okhttp3.OkHttpClient;
import okio.Buffer;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;

/** Standalone local evaluation entry point. The transport interceptor stops before network I/O. */
public class ConsumerRagPreflight {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String MODEL = "gpt-5.4-mini-2026-03-17";
    private static final Path DATA = Path.of("scripts/evaluation");

    private static void check(boolean condition, String reason) {
        if (!condition) throw new IllegalStateException(reason);
    }

    private record Admin(URI base, String cookie, String csrf) {
        JsonNode post(String path, Map<String,Object> body) throws Exception {
            var request = HttpRequest.newBuilder(base.resolve(path)).header("Cookie",cookie)
                    .header("X-XSRF-TOKEN",csrf).header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body))).build();
            var response = HttpClient.newHttpClient().send(request,HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode()!=200) {
                String code=JSON.readTree(response.body()).path("code").asString("");
                throw new IllegalStateException("Admin registration HTTP "+response.statusCode()+" "+
                        (code.matches("[A-Z_0-9]{1,80}")?code:"UNKNOWN_CODE"));
            }
            return JSON.readTree(response.body());
        }
    }

    public static void main(String[] args) throws Exception {
        run(args,(ctx,out) -> {});
    }

    interface AfterPreflight {
        void run(org.springframework.context.ApplicationContext ctx, Path out) throws Exception;
    }

    static void run(String[] args, AfterPreflight next) throws Exception {
        DocumentHybridScenario.verifyIsolation();
        var out = Path.of(System.getenv("CONSUMER_EVALUATION_OUTPUT"));
        var assembly = JSON.readTree(Files.readAllBytes(DATA.resolve("consumer-initial-editions.json")));
        var baseline = JSON.readTree(Files.readAllBytes(DATA.resolve("consumer-initial-search-results.json")));
        var plan = JSON.readTree(Files.readAllBytes(DATA.resolve("consumer-initial-rag-plan.json")));
        try (var ctx = SpringApplication.run(FinancialHelperBackendApplication.class,args)) {
            var db = ctx.getBean(JdbcTemplate.class);
            var account = ctx.getBean(AccountSessionService.class).createSession(AccountProvider.NAVER,UUID.randomUUID().toString(),"격리평가");
            var base = URI.create("http://127.0.0.1:"+ctx.getEnvironment().getRequiredProperty("local.server.port")+"/api/v1/");
            var csrf = HttpClient.newHttpClient().send(HttpRequest.newBuilder(base.resolve("session")).GET().build(),
                    HttpResponse.BodyHandlers.discarding()).headers().firstValue("X-XSRF-TOKEN").orElseThrow();
            var admin = new Admin(base,ctx.getBean(AccountProperties.class).cookieName()+"="+account.rawToken()+"; XSRF-TOKEN="+csrf,csrf);
            db.update("insert into source_reviewer_grant(account_id,granted_by) values (?,'isolated-evaluation')",account.account().getId());
            var docs = new HashMap<String,JsonNode>();
            for (var doc : assembly.path("editions")) {
                var url = doc.path("url").asString();
                if (Set.of("consumer-generation-final","consumer-generation-closeout","consumer-minimal","consumer-final-retrieval").contains(out.getParent().getFileName().toString())) {
                    docs.put(url,doc);
                    Files.writeString(out.resolve("registered-urls.txt"),url+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);
                    continue;
                }
                var req = new HashMap<String,Object>(Map.of("url",url,"basisUrl",doc.path("basisUrl").asString(),"rightsConfirmed",true,
                        "reason","금융위원회 제공 텍스트 제1유형, 출처 표시 및 승인된 본문 최소 범위. "+doc.path("answerScope").asString()));
                if (!doc.path("reviewedBodySha256").isNull()) {
                    var preview = admin.post("source-review/managed-documents/policy-news/preview",Map.of("url",url,"basisUrl",url,
                            "reason",req.get("reason"),"inspectionConfirmed",true));
                    check(preview.path("reviewedBodySha256").equals(doc.path("reviewedBodySha256"))
                            && SourceHashing.sha256(preview.path("text").asString()).equals(doc.path("normalizedSha256").asString()),"Policy news review changed");
                    req.put("reviewedBodySha256",preview.path("reviewedBodySha256").asString());
                }
                admin.post("source-review/managed-documents",req);
                docs.put(url,doc);
                Files.writeString(out.resolve("registered-urls.txt"),url+"\n", StandardOpenOption.CREATE,StandardOpenOption.APPEND);
                System.out.println("VERIFIED registered " + url);
            }
            var generation = db.queryForObject("select active_id from document_search_pointer where singleton",UUID.class);
            var corpus = ctx.getBean(DocumentSearchCorpus.class);
            var members = corpus.read(generation,null,true);
            var evidence = ctx.getBean(DocumentRagEvidence.class);
            var catalogue = ctx.getBean(PublicDocumentCatalog.class);
            var expected = new TreeSet<String>();
            for (var loc : baseline.path("catalog")) if (loc.get(3).asBoolean())
                expected.add(loc.get(0).asString()+"#"+loc.get(1).asInt()+"-"+loc.get(2).asInt());
            var actual = new TreeSet<String>();
            var inventory = new ArrayList<Object>();
            for (var member : members.values()) {
                var p = member.passage();
                var doc = docs.get(p.url());
                check(doc!=null && p.version()==doc.path("version").asInt(),"Unexpected edition");
                var row = db.queryForMap("select content_sha256,normalized_content from source_document where id=?",p.documentId());
                check(row.get("content_sha256").equals(doc.path("normalizedSha256").asString())
                        && row.get("normalized_content").toString().substring(p.start(),p.end()).equals(p.body()),"Source hash or offsets changed");
                var result = new DocumentHybridSearch.Result(generation,List.of(),List.of(),List.of(p),0,0,0);
                var eligible = evidence.read(result);
                check(eligible.size()==1 && catalogue.current(List.of(evidence.reference(eligible.getFirst()))),"Evidence rights changed");
                actual.add(p.url()+"#"+p.start()+"-"+p.end());
                inventory.add(Map.of("chunk",p.chunkId(),"url",p.url(),"start",p.start(),"end",p.end(),"bodySha256",SourceHashing.sha256(p.body()),
                        "usageReview",member.usage()));
            }
            check(actual.size()==45 && actual.equals(expected) && corpus.read(generation).size()==45 && docs.size()==12,"Unexpected index membership");
            Files.writeString(out.resolve("index.json"),JSON.writeValueAsString(Map.of("generation",generation,"members",inventory)));
            var search = ctx.getBean(DocumentHybridSearch.class);
            var transport = new RagChatTransport(URI.create("http://127.0.0.1:1/v1/chat/completions"),MODEL,"inert-fixture");
            var clientField = GuidanceStudy.field(RagChatTransport.class,"http");
            var capture = new ArrayList<byte[]>();
            clientField.set(transport,((OkHttpClient)clientField.get(transport)).newBuilder().addInterceptor(chain -> {
                var bytes = new Buffer();
                Objects.requireNonNull(chain.request().body()).writeTo(bytes);
                capture.add(bytes.readByteArray());
                throw new IOException("OFFLINE_PREFLIGHT");
            }).build());
            String gen = (String) GuidanceStudy.field(GuidanceTurn.class,"GENERATE").get(null);
            String initial = (String) GuidanceStudy.field(GuidanceTurn.class,"INITIAL").get(null);
            String review = (String) GuidanceStudy.field(GuidanceTurn.class,"REVIEW").get(null);
            var preflight = new ArrayList<Object>();
            int ordinal = 0;
            var inputs = new ArrayList<JsonNode>();
            if (out.getParent().endsWith("consumer-final-retrieval")) {
                for(var q:JSON.readTree(Files.readAllBytes(DATA.resolve("consumer-natural-queries.json"))))
                    if(Set.of("H01","H12","N06","N08").contains(q.path("id").asString())) inputs.add(q);
                check(inputs.size()==4,"Four frozen questions required");
            } else if (Set.of("consumer-generation-remaining","consumer-generation-final","consumer-generation-closeout","consumer-minimal").contains(out.getParent().getFileName().toString())) {
                for (var c : readCases("consumer-generation-holdout","cases"))
                    if (!Set.of("G01","G02").contains(c.path("id").asString())) inputs.add(c);
                for (var c : readCases("consumer-natural-protocol","cases"))
                    if ("N04".equals(c.path("id").asString())) inputs.add(c);
                for (var c : readCases("consumer-quality-holdout","liveCases"))
                    if ("C1".equals(c.path("id").asString())) inputs.add(c);
                check(inputs.size()==6,"Expected six remaining questions");
            } else plan.path("cases").forEach(inputs::add);
            for (var c : inputs) {
                String q = c.path("question").asString();
                var hits = search.searchPublic(q);
                check(generation.equals(hits.indexId()),"Search generation changed");
                var input = new LinkedHashMap<String,Object>();
                input.put("question",q);
                input.put("selections",List.of());
                var offered = DocumentRagService.offer(input,evidence.read(hits),JSON);
                check(!offered.isEmpty(),"No eligible passages");
                var refs = offered.values().stream().map(evidence::reference).toList();
                check(catalogue.current(refs),"Stale evidence");
                boolean control = c.path("verificationOnly").asBoolean(false);
                var draft = Map.of("status","FULL","blocks",List.of(),"questions",List.of());
                if (control) input.put("draft",draft); // Minimum envelope only; never dispatched.
                try {
                    transport.exchange(control ? review : gen+initial,input,new RagChatTransport.Observation(),
                            control ? DocumentResponseFormat.guidanceReview(DocumentRagService.Status.FULL) : FinancialGuidance.INITIAL);
                    throw new IllegalStateException("Unexpected transport result");
                } catch (IOException stopped) {
                    check(capture.size()==1,"Missing serialized product request");
                }
                byte[] bytes = capture.removeFirst();
                Files.write(out.resolve("wire-"+(++ordinal)+".json"),bytes);
                preflight.add(Map.of("case",ordinal,"item",c.path("id").asString(""),"controlMinimum",control,"generation",generation,
                        "offeredChunks",refs.stream().map(DocumentRagEvidence.Reference::chunk).toList(),"wireBytes",bytes.length,
                        "existingMeterInputBound",bytes.length+128,"wireSha256",SourceHashing.sha256(bytes)));
            }
            Files.writeString(out.resolve("preflight.json"),JSON.writeValueAsString(preflight));
            System.out.println("VERIFIED isolated corpus, current rights and all preflight requests. External completions 0.");
            next.run(ctx,out);
        }
    }

    private static JsonNode readCases(String file,String field) throws IOException {
        return JSON.readTree(Files.readAllBytes(DATA.resolve(file+".json"))).path(field);
    }
}
