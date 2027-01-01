package com.financialhelper.retrieval;

import com.financialhelper.FinancialHelperBackendApplication;
import com.financialhelper.account.*;
import com.financialhelper.source.SourceHashing;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;

/** Read-only external source access; all registrations target a checked disposable V83 clone. */
public class ExpansionRegistrationCheck {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String ADMIN = "source-review/managed-documents";
    private static void require(boolean ok) { if (!ok) throw new IllegalStateException("Expansion inventory mismatch"); }

    public static void main(String[] args) throws Exception {
        DocumentHybridScenario.verifyIsolation();
        Path plan=Path.of("scripts/evaluation/local-corpus-expansion.json");
        Path out=Path.of(System.getenv("CONSUMER_EVALUATION_OUTPUT"));
        var docs=JSON.readTree(Files.readAllBytes(plan)).path("candidates");
        boolean register="register".equals(System.getenv("EXPANSION_STAGE"));
        try(var app=SpringApplication.run(FinancialHelperBackendApplication.class,args)) {
            var db=app.getBean(JdbcTemplate.class);
            var corpus=app.getBean(DocumentSearchCorpus.class);
            var evidence=app.getBean(DocumentRagEvidence.class);
            var hybrid=app.getBean(DocumentHybridSearch.class);
            var original=db.queryForObject("select active_id from document_search_pointer where singleton",UUID.class);
            var baseline=corpus.read(original,null,true);
            var expected=new HashSet<String>();
            for(var m:baseline.values()) expected.add(m.passage().url());
            require(baseline.size()==32 && expected.size()==8 && app.getBeansOfType(GuidanceModel.class).isEmpty());
            var login=app.getBean(AccountSessionService.class).createSession(AccountProvider.NAVER,UUID.randomUUID().toString(),"격리검토");
            db.update("insert into source_reviewer_grant(account_id,granted_by) values (?,'expansion-rehearsal')",login.account().getId());
            var base=URI.create("http://127.0.0.1:"+app.getEnvironment().getRequiredProperty("local.server.port")+"/api/v1/");
            var csrf=HttpClient.newHttpClient().send(HttpRequest.newBuilder(base.resolve("session")).GET().build(),
                    HttpResponse.BodyHandlers.discarding()).headers().firstValue("X-XSRF-TOKEN").orElseThrow();
            var client=new ConsumerRegistrationCheck.Client(base,csrf,app.getBean(AccountProperties.class).cookieName()+"="+login.rawToken()+"; XSRF-TOKEN="+csrf);
            var rows=new ArrayList<Map<String,Object>>();
            String control="https://m.korea.kr/briefing/pressReleaseView.do?newsId=156578771";
            var known=com.financialhelper.source.PressEditionInspection.read(app,control);
            require(baseline.values().stream().anyMatch(m->control.equals(m.passage().url())
                    && m.passage().documentHash().equals(known.get("reviewedBodySha256"))));
            for(var d:docs) {
                if(register && !d.hasNonNull("question")) continue;
                String url=d.path("url").asString();
                require(!expected.contains(url));
                var row=new LinkedHashMap<String,Object>();
                rows.add(row); row.put("url",url);
                try {
                    boolean press="m.korea.kr".equals(URI.create(url).getHost());
                    JsonNode preview=press ? JSON.valueToTree(com.financialhelper.source.PressEditionInspection.read(app,url))
                            : client.request(ADMIN+"/policy-news/preview",Map.of("url",url,"basisUrl",url,
                            "reason","본문만 사용하며 그림·캡션 없이 조건과 예외를 확인할 수 있는지 검토","inspectionConfirmed",true),true);
                    row.put("reviewedBodySha256",preview.path("reviewedBodySha256").asString());
                    row.put("excludedFigures",preview.path("excludedFigures").asInt());
                    if(!register) {
                        Files.writeString(out.resolve("preview-"+URI.create(url).getQuery().substring(7)+".txt"),preview.path("text").asString());
                        continue;
                    }
                    require(preview.path("reviewedBodySha256").equals(d.path("reviewedBodySha256")));
                    var request=new HashMap<String,Object>(Map.of("url",url,"basisUrl",url,"rightsConfirmed",true,"reason",d.path("scope").asString()));
                    if(!press) request.put("reviewedBodySha256",d.path("reviewedBodySha256").asString());
                    client.request(ADMIN,request,true);
                    expected.add(url);
                } catch(RuntimeException e) {
                    row.put("hold",e instanceof IllegalStateException ? e.getMessage() : e.getClass().getSimpleName());
                    row.put("stage",Arrays.stream(e.getStackTrace()).filter(f->f.getClassName().startsWith("com.financialhelper"))
                            .limit(3).map(f->f.getClassName().substring(f.getClassName().lastIndexOf('.')+1)+"."+f.getMethodName()).toList());
                } finally {
                    Files.writeString(out.resolve("expansion.json"),JSON.writerWithDefaultPrettyPrinter().writeValueAsString(rows));
                }
            }
            if(!register) return;
            var generation=db.queryForObject("select active_id from document_search_pointer where singleton",UUID.class);
            var members=corpus.read(generation,null,true);
            require(members.keySet().containsAll(baseline.keySet()) && members.keySet().equals(corpus.read(generation).keySet()));
            for(boolean ai:List.of(false,true)) {
                var actual=new HashSet<String>();
                for(int page=0;;page++) {
                    var list=client.request("official-documents?forGuidance="+ai+"&page="+page,null,false);
                    for(var doc:list.path("documents")) actual.add(doc.path("url").asString());
                    if(!list.path("hasNext").asBoolean()) break;
                }
                require(actual.equals(expected));
            }
            var activeUrls=new HashSet<String>();
            for(var m:members.values()) activeUrls.add(m.passage().url());
            require(activeUrls.equals(expected));
            for(var row:rows) {
                if(row.containsKey("hold")) continue;
                String url=(String)row.get("url");
                var d=docs.valueStream().filter(doc->url.equals(doc.path("url").asString())).findFirst().orElseThrow();
                var spans=new TreeMap<Integer,Object>();
                for(var m:members.values()) {
                    var p=m.passage();
                    if(!url.equals(p.url())) continue;
                    var body=db.queryForObject("select normalized_content from source_document where id=?",String.class,p.documentId());
                    require(SourceHashing.sha256(body).equals(p.documentHash()) && body.substring(p.start(),p.end()).equals(p.body())
                            && SourceHashing.sha256(p.body()).equals(p.bodyHash()));
                    if("m.korea.kr".equals(URI.create(url).getHost())) require(p.documentHash().equals(d.path("reviewedBodySha256").asString()));
                    var refs=evidence.read(new DocumentHybridSearch.Result(generation,List.of(),List.of(),List.of(p),0,0,0));
                    require(refs.size()==1 && evidence.current(List.of(evidence.reference(refs.getFirst()))));
                    row.put("metadata",db.queryForMap("select title,organization_name,published_at::text,document_version,content_sha256 from source_document where id=?",p.documentId()));
                    spans.put(p.start(),List.of(p.end(),p.bodyHash()));
                }
                require(!spans.isEmpty());
                row.put("chunksByStart",spans);
                String q=d.path("question").asString();
                var results=client.request("official-documents/search",Map.of("question",q),false);
                row.put("publicHit",results.valueStream().anyMatch(hit->url.equals(hit.at("/document/url").asString()) && !hit.path("excerpts").isEmpty()));
                var offered=evidence.read(hybrid.searchPublic(q));
                row.put("aiEligibleHit",offered.stream().anyMatch(e->url.equals(e.source().url())));
                var coverage=new LinkedHashMap<String,Boolean>();
                for(var term:d.path("anchors")) {
                    String anchor=term.asString();
                    boolean indexed=members.values().stream().map(DocumentSearchCorpus.Member::passage)
                            .anyMatch(p->url.equals(p.url()) && p.body().contains(anchor));
                    require(indexed);
                    coverage.put(anchor,offered.stream().filter(e->url.equals(e.source().url()))
                            .anyMatch(e->e.model().body().text().contains(anchor) ||
                                    e.model().tableContext().stream().anyMatch(s->s.text().contains(anchor))));
                }
                row.put("anchorsInOfferedEvidence",coverage);
            }
            Files.writeString(out.resolve("expansion.json"),JSON.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of(
                    "originalGeneration",original,"generation",generation,"publicAndGuidanceEditions",expected.size(),
                    "members",members.size(),"baselineMembersRetained",baseline.size(),"checks",rows)));
        }
    }
}
