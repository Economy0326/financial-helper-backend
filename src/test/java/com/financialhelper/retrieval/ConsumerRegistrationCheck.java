package com.financialhelper.retrieval;

import com.financialhelper.FinancialHelperBackendApplication;
import com.financialhelper.account.AccountProperties;
import com.financialhelper.account.AccountProvider;
import com.financialhelper.account.AccountSessionService;
import com.financialhelper.source.SourceHashing;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;

/** Fresh isolated corpus. No provider transport, credentials or business database. */
public class ConsumerRegistrationCheck {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Path FIXTURES = Path.of("scripts/evaluation");
    private static final String ADMIN = "source-review/managed-documents";

    private record Client(URI base, String csrf, String cookie) {
        JsonNode request(String path, Map<String,Object> body, boolean admin) throws Exception {
            var builder = HttpRequest.newBuilder(base.resolve(path)).header("Cookie",admin ? cookie : "XSRF-TOKEN="+csrf);
            if (body != null) builder.header("X-XSRF-TOKEN",csrf).header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
            var response = HttpClient.newHttpClient().send(builder.build(),HttpResponse.BodyHandlers.ofByteArray());
            var result = JSON.readTree(response.body());
            if (response.statusCode()!=200) throw new IllegalStateException(path+" HTTP "+response.statusCode()+" "+result.path("error").path("code").asString(""));
            return result;
        }
    }

    public static void main(String[] args) throws Exception {
        DocumentHybridScenario.verifyIsolation();
        var editions=JSON.readTree(Files.readAllBytes(FIXTURES.resolve("consumer-initial-editions.json")));
        var catalog=JSON.readTree(Files.readAllBytes(FIXTURES.resolve("consumer-initial-search-results.json"))).path("catalog");
        Set<String> allowed=null;
        if(System.getenv("REHEARSAL_EDITION_LIST")!=null) {
            allowed=Set.copyOf(Files.readAllLines(Path.of(System.getenv("REHEARSAL_EDITION_LIST"))));
            if(allowed.size()!=8) throw new IllegalStateException("Expected the approved eight URL list");
        }
        var output=Path.of(System.getenv("CONSUMER_EVALUATION_OUTPUT")).resolve("registration.json");
        try(var ctx=SpringApplication.run(FinancialHelperBackendApplication.class,args)) {
            var db=ctx.getBean(JdbcTemplate.class);
            var account=ctx.getBean(AccountSessionService.class).createSession(AccountProvider.NAVER,UUID.randomUUID().toString(),"격리검토");
            db.update("insert into source_reviewer_grant(account_id,granted_by) values (?,'isolated-check')",account.account().getId());
            var base=URI.create("http://127.0.0.1:"+ctx.getEnvironment().getRequiredProperty("local.server.port")+"/api/v1/");
            var csrf=HttpClient.newHttpClient().send(HttpRequest.newBuilder(base.resolve("session")).GET().build(),HttpResponse.BodyHandlers.discarding())
                    .headers().firstValue("X-XSRF-TOKEN").orElseThrow();
            var client=new Client(base,csrf,ctx.getBean(AccountProperties.class).cookieName()+"="+account.rawToken()+"; XSRF-TOKEN="+csrf);
            var rows=new ArrayList<Map<String,Object>>();
            for(var edition:editions.path("editions")) {
                var url=edition.path("url").asString();
                if(allowed!=null && !allowed.contains(url)) continue;
                var row=new LinkedHashMap<String,Object>();
                rows.add(row);
                row.put("url",url);
                var request=new HashMap<String,Object>(Map.of("url",url,"basisUrl",edition.path("basisUrl").asString(),
                        "rightsConfirmed",true,"reason",editions.path("basis").asString()+" "+edition.path("answerScope").asString()));
                try {
                    if (!edition.path("reviewedBodySha256").isNull()) {
                        var preview=client.request(ADMIN+"/policy-news/preview",Map.of("url",url,"basisUrl",url,"reason",request.get("reason"),"inspectionConfirmed",true),true);
                        row.put("excludedFigures",preview.path("excludedFigures").asInt());
                        if (!preview.path("reviewedBodySha256").equals(edition.path("reviewedBodySha256"))) throw new IllegalStateException("REVIEWED_BODY_CHANGED");
                        request.put("reviewedBodySha256",preview.path("reviewedBodySha256").asString());
                    }
                    client.request(ADMIN,request,true);
                    var stored=db.queryForMap("select title,organization_name,published_at::text,document_version,content_sha256 from source_document where canonical_url=? and status='ACTIVE'",url);
                    row.putAll(stored);
                    row.put("matchesEdition",stored.get("content_sha256").equals(edition.path("normalizedSha256").asString())
                        && stored.get("title").equals(edition.path("title").asString()) && stored.get("published_at").equals(edition.path("published").asString())
                        && stored.get("organization_name").equals(editions.path("provider").asString()) && stored.get("document_version").equals(edition.path("version").asInt()));
                } catch (IllegalStateException ex) {
                    row.put("hold",ex.getMessage());
                }
                Files.writeString(output,JSON.writerWithDefaultPrettyPrinter().writeValueAsString(rows));
                System.out.println("VERIFIED registration inspected "+url+" "+row.getOrDefault("hold",row.get("matchesEdition")));
            }
            var generation=db.queryForObject("select active_id from document_search_pointer where singleton",UUID.class);
            if(generation==null) throw new IllegalStateException("No published generation; see "+output);
            var members=ctx.getBean(DocumentSearchCorpus.class).read(generation,null,true);
            var evidence=ctx.getBean(DocumentRagEvidence.class);
            var search=ctx.getBean(DocumentHybridSearch.class);
            var publicDocs=new HashSet<String>();
            var aiDocs=new HashSet<String>();
            for(boolean ai:List.of(false,true)) for(int page=0;;page++){
                var result=client.request("official-documents?forGuidance="+ai+"&page="+page,null,false);
                for(var doc:result.path("documents")) (ai?aiDocs:publicDocs).add(doc.path("url").asString());
                if(!result.path("hasNext").asBoolean()) break;
            }
            for(var row:rows) {
                String url=(String) row.get("url");
                var expected=new TreeSet<String>();
                for(var loc:catalog) if(loc.get(0).asString().equals(url) && loc.get(3).asBoolean()) expected.add(loc.get(1).asInt()+"-"+loc.get(2).asInt());
                var located=new TreeMap<String,String>();
                for(var member:members.values()) {
                    var p=member.passage();
                    if(!p.url().equals(url)) continue;
                    var text=db.queryForObject("select normalized_content from source_document where id=?",String.class,p.documentId());
                    if(!text.substring(p.start(),p.end()).equals(p.body())) throw new IllegalStateException("Chunk text mismatch");
                    var refs=evidence.read(new DocumentHybridSearch.Result(generation,List.of(),List.of(),List.of(p),0,0,0));
                    if(refs.size()!=1 || !evidence.current(List.of(evidence.reference(refs.getFirst())))) throw new IllegalStateException("Evidence no longer current");
                    located.put(p.start()+"-"+p.end(),SourceHashing.sha256(p.body()));
                }
                row.put("chunkHashesByUtf16",located);
                row.put("matchesOffsets",located.keySet().equals(expected));
                row.put("publicListed",publicDocs.contains(url));
                row.put("aiListed",aiDocs.contains(url));
                if(!located.isEmpty()) {
                    String question=(String)row.get("title");
                    var hits=client.request("official-documents/search",Map.of("question",question),false);
                    row.put("publicSearchFound",hits.valueStream().anyMatch(hit->url.equals(hit.path("document").path("url").asString())));
                    row.put("aiEvidenceFound",evidence.read(search.searchPublic(question)).stream().anyMatch(e->e.source().url().equals(url)));
                }
            }
            if(allowed!=null) {
                if(!publicDocs.equals(allowed) || !aiDocs.equals(allowed) || members.size()!=32 || rows.size()!=allowed.size())
                    throw new IllegalStateException("Candidate publication inventory mismatch");
                for(var row:rows) for(String key:List.of("matchesEdition","matchesOffsets","publicSearchFound","aiEvidenceFound"))
                    if(!Boolean.TRUE.equals(row.get(key))) throw new IllegalStateException("Candidate check failed: "+key);
                var managed=client.request(ADMIN+"?page=0",null,true);
                var adminUrls=new HashSet<String>();
                for(var doc:managed.path("items")) if(doc.path("searchable").asBoolean()) adminUrls.add(doc.path("url").asString());
                if(!adminUrls.equals(allowed) || managed.path("hasNext").asBoolean()) throw new IllegalStateException("Unexpected managed inventory");
                var first=rows.getFirst();
                String url=(String)first.get("url");
                try {
                    client.request(ADMIN,Map.of("url",url,"basisUrl",url,"rightsConfirmed",true,"reason",editions.path("basis").asString()),true);
                    throw new IllegalStateException("Duplicate accepted");
                } catch(IllegalStateException failure) {
                    if(!failure.getMessage().endsWith("HTTP 409 DOCUMENT_ALREADY_MANAGED")) throw failure;
                }
                if(!generation.equals(db.queryForObject("select active_id from document_search_pointer where singleton",UUID.class)))
                    throw new IllegalStateException("Duplicate changed generation");
            }
            Files.writeString(output,JSON.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of("generation",generation,"members",members.size(),"editions",rows)));
            System.out.println("VERIFIED registration report "+output);
        }
    }
}
