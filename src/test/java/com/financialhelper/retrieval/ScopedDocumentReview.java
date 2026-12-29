package com.financialhelper.retrieval;

import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;

/** Only called after the existing isolated-restore and synthetic reviewer checks. */
final class ScopedDocumentReview {
    static void run(ConfigurableApplicationContext app,String base,String fixtureCookie,Set<String> originals,UUID oldIndex) throws Exception {
        var json=new JsonMapper();
        var db=app.getBean(JdbcTemplate.class);
        var corpus=app.getBean(DocumentSearchCorpus.class);
        var search=app.getBean(DocumentHybridSearch.class);
        var reader=app.getBean(DocumentRagEvidence.class);
        var before=corpus.read(oldIndex,null,true);
        check(originals.size()==9 && before.size()==34 && app.getBeansOfType(GuidanceModel.class).isEmpty(),"restore or AI setting");
        var child=new ProcessBuilder(System.getenv("VERIFY_PYTHON"),"-B","scripts/local/published_frontend.py")
            .redirectOutput(ProcessBuilder.Redirect.INHERIT).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        var kv=fixtureCookie.split("=",2);
        try(var stdin=child.getOutputStream()) { stdin.write(json.writeValueAsBytes(Map.of("name",kv[0],"value",kv[1]))); }
        check(child.waitFor()==0,"admin browser verification");
        var active=db.queryForObject("select active_id from document_search_pointer where singleton",UUID.class);
        var after=corpus.read(active,null,true);
        check(!oldIndex.equals(active) && after.entrySet().containsAll(before.entrySet()),"original members");
        var manifest = "1".equals(System.getenv("VERIFY_FINAL_DISCOVERY"))
                ? "final-discovery-candidates.json" : "scoped-document-review.json";
        var cases=json.readTree(Files.readAllBytes(Path.of("scripts/evaluation", manifest)));
        var expected=new HashSet<>(originals);
        var results=new ArrayList<Map<String,Object>>();
        var client=HttpClient.newHttpClient();
        var csrf=client.send(HttpRequest.newBuilder(URI.create(base+"session")).GET().build(),HttpResponse.BodyHandlers.discarding())
            .headers().firstValue("X-XSRF-TOKEN").orElseThrow();
        for(var doc:cases) {
            var url=doc.path("url").asString();
            check(expected.add(url),"new document");
            var question=doc.path("question").asString();
            var req=HttpRequest.newBuilder(URI.create(base+"official-documents/search")).header("Cookie","XSRF-TOKEN="+csrf)
                .header("X-XSRF-TOKEN",csrf).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(Map.of("question",question)))).build();
            var response=client.send(req,HttpResponse.BodyHandlers.ofByteArray());
            check(response.statusCode()==200,"public HTTP");
            boolean publicHit=json.readTree(response.body()).valueStream().anyMatch(h->url.equals(h.at("/document/url").asString()));
            var hits=search.searchPublic(question);
            var input=new LinkedHashMap<String,Object>();
            input.put("question",question);
            input.put("selections",List.of());
            var offered=GuidanceContract.offer(input,reader.read(hits),json).values().stream()
                    .filter(e->url.equals(e.source().url())).toList();
            check(active.equals(hits.indexId()) && reader.current(offered.stream().map(reader::reference).toList()),"evidence snapshot");
            var anchors=doc.path("anchors").valueStream().map(a->a.asString()).toList();
            var texts=offered.stream().map(e->e.model().body().text()).toList();
            results.add(Map.of("url",url,"chunks",after.values().stream().filter(m->url.equals(m.passage().url())).count(),
                "publicHit",publicHit,"offeredRanks",offered.stream().map(e->e.model().rank()).toList(),
                "anchorsInOfferedDocument",anchors.stream().filter(a->texts.stream().anyMatch(t->t.contains(a))).toList(),
                "allAnchorsInOneOfferedChunk",texts.stream().anyMatch(t->anchors.stream().allMatch(t::contains))));
        }
        var urls=new HashSet<String>();
        after.values().forEach(m->urls.add(m.passage().url()));
        check(expected.equals(urls),"public corpus");
        for(boolean ai:List.of(false,true)) {
            var catalog=new HashSet<String>();
            for(int page=0;;page++) {
                var res=client.send(HttpRequest.newBuilder(URI.create(base+"official-documents?forGuidance="+ai+"&page="+page)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
                check(res.statusCode()==200,"catalog HTTP");
                var body=json.readTree(res.body());
                body.path("documents").forEach(d->catalog.add(d.path("url").asString()));
                if(!body.path("hasNext").asBoolean()) break;
            }
            check(catalog.equals(expected),"catalog membership");
        }
        String mixedQuestion="예금보호한도 인상은 언제 발표했고 언제 실제 시행됐나요? 퇴직연금도 모두 같은 보호를 받나요?";
        var mixedInput=new LinkedHashMap<String,Object>(Map.of("question",mixedQuestion,"selections",List.of()));
        var combined=GuidanceContract.offer(mixedInput,reader.read(search.searchPublic(mixedQuestion)),json)
            .values().stream().map(e->Map.of("rank",e.model().rank(),"url",e.source().url(),"published",e.model().published().toString())).toList();
        Files.writeString(Path.of(System.getenv("VERIFY_REPORT")),json.writerWithDefaultPrettyPrinter().writeValueAsString(
            Map.of("editions",urls.size(),"members",after.size(),"previousMembers",before.size(),"documents",results,
                   "combinedQuestion",mixedQuestion,"combinedOffered",combined)));
        System.out.printf("VERIFIED scoped isolated editions %d, members %d%n",urls.size(),after.size());
    }
    private static void check(boolean ok,String message) { if(!ok) throw new AssertionError(message); }
}
