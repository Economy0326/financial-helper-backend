package com.financialhelper.retrieval;

import com.financialhelper.FinancialHelperBackendApplication;
import com.financialhelper.account.*;
import com.financialhelper.source.SourceHashing;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;

public class PublishedRestoreScenario {
    private static final JsonMapper JSON = new JsonMapper();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    public static void main(String[] args) throws Exception {
        DocumentHybridScenario.verifyIsolation();
        var sync = Path.of(System.getenv("VERIFY_SYNC"));
        var expected = Set.copyOf(Files.readAllLines(sync.resolve("published-urls.txt")));
        try (var app = SpringApplication.run(FinancialHelperBackendApplication.class, args)) {
            var db = app.getBean(JdbcTemplate.class);
            var search = app.getBean(DocumentHybridSearch.class);
            var corpus = app.getBean(DocumentSearchCorpus.class);
            var evidence = app.getBean(DocumentRagEvidence.class);
            var base = "http://127.0.0.1:" + app.getEnvironment().getRequiredProperty("local.server.port") + "/api/v1/";
            Files.writeString(sync.resolve("backend-url"), base);
            var original = db.queryForObject("select active_id from document_search_pointer where singleton", UUID.class);
            if ("1".equals(System.getenv("VERIFY_PUBLISHED_RESTART"))) {
                require(original.toString().equals(Files.readString(sync.resolve("stack-generation"))), "persistent generation");
                var token = CLIENT.send(HttpRequest.newBuilder(URI.create(base+"session")).GET().build(),HttpResponse.BodyHandlers.discarding())
                        .headers().firstValue("X-XSRF-TOKEN").orElseThrow();
                verify(base, token, expected, original, corpus, search, evidence);
                signal(sync, "frontend-ready", "frontend-checked");
                return;
            }
            var account = app.getBean(AccountSessionService.class).createSession(AccountProvider.NAVER, UUID.randomUUID().toString(), "fixture");
            var cookie = app.getBean(AccountProperties.class).cookieName() + "=" + account.rawToken();
            var admin = HttpRequest.newBuilder(URI.create(base + "source-review/managed-documents")).header("Cookie", cookie).GET().build();
            require(CLIENT.send(admin,HttpResponse.BodyHandlers.discarding()).statusCode()==403, "unprivileged account");
            db.update("insert into source_reviewer_grant(account_id,granted_by) values (?,'isolated-restore')",account.account().getId());
            var result = CLIENT.send(admin,HttpResponse.BodyHandlers.ofByteArray());
            require(result.statusCode()==200, "admin HTTP");
            var adminUrls = new HashSet<String>();
            for(var row:JSON.readTree(result.body()).path("items")) if(row.path("searchable").asBoolean()) adminUrls.add(row.path("url").asString());
            require(adminUrls.equals(expected), "admin cohort");
            if ("1".equals(System.getenv("VERIFY_SCOPED_ADMIN_UI"))) {
                ScopedDocumentReview.run(app, base, cookie, expected, original);
                return;
            }
            var csrf = CLIENT.send(HttpRequest.newBuilder(URI.create(base+"session")).GET().build(),HttpResponse.BodyHandlers.discarding())
                    .headers().firstValue("X-XSRF-TOKEN").orElseThrow();
            verify(base, csrf, expected, original, corpus, search, evidence);
            if ("1".equals(System.getenv("VERIFY_STACK_RESTART"))) {
                Files.writeString(sync.resolve("stack-generation"), original.toString());
                return;
            }
            signal(sync, "simulate-loss", "loss-ready");
            try {
                search.searchPublic("공식문서");
                throw new AssertionError("Missing index was served");
            } catch (KureRuntimeException expectedFailure) {
                System.out.println("VERIFIED missing generation blocked");
            }
            var principal = new AccountPrincipal(account.account().getId(),AccountProvider.NAVER,"fixture");
            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal,null,List.of()));
            UUID rebuilt;
            try { rebuilt = search.rebuild(); } finally { SecurityContextHolder.clearContext(); }
            require(!original.equals(rebuilt), "new generation");
            signal(sync, "restart-rebuilt", "rebuilt-ready");
            verify(base, csrf, expected, rebuilt, corpus, search, evidence);
        }
    }

    private static void signal(Path base,String command,String reply) throws Exception {
        Files.createFile(base.resolve(command));
        long until=System.nanoTime()+java.time.Duration.ofMinutes(10).toNanos();
        while(!Files.exists(base.resolve(reply))) {
            require(System.nanoTime()<until,"isolated runtime deadline");
            Thread.sleep(250);
        }
    }

    private static void verify(String base,String csrf,Set<String> expected,UUID generation,
                               DocumentSearchCorpus corpus,DocumentHybridSearch search,DocumentRagEvidence evidence) throws Exception {
        for(boolean ai:List.of(false,true)) {
            var urls=new HashSet<String>();
            for(int page=0;;page++) {
                var response=CLIENT.send(HttpRequest.newBuilder(URI.create(base+"official-documents?forGuidance="+ai+"&page="+page))
                        .GET().build(),HttpResponse.BodyHandlers.ofByteArray());
                require(response.statusCode()==200,"list HTTP");
                var body=JSON.readTree(response.body());
                for(var doc:body.path("documents")) urls.add(doc.path("url").asString());
                if(!body.path("hasNext").asBoolean()) break;
            }
            require(urls.equals(expected),"published cohort");
        }
        var members=corpus.read(generation,null,true);
        require(members.size()==Integer.parseInt(System.getenv("VERIFY_PUBLISHED_MEMBERS")),"restored members");
        var titles=new TreeMap<String,String>();
        for(var member:members.values()) {
            var p=member.passage();
            require(expected.contains(p.url()) && SourceHashing.sha256(p.body()).equals(p.bodyHash()),"chunk fingerprint");
            var refs=evidence.read(new DocumentHybridSearch.Result(generation,List.of(),List.of(),List.of(p),0,0,0));
            require(refs.size()==1 && evidence.current(List.of(evidence.reference(refs.getFirst()))),"citation or permission");
            titles.put(p.url(),p.title());
        }
        require(titles.keySet().equals(expected),"all versions");
        for(var doc:titles.entrySet()) {
            var req=HttpRequest.newBuilder(URI.create(base+"official-documents/search")).header("Cookie","XSRF-TOKEN="+csrf)
                    .header("X-XSRF-TOKEN",csrf).header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(Map.of("question",doc.getValue())))).build();
            var response=CLIENT.send(req,HttpResponse.BodyHandlers.ofByteArray());
            require(response.statusCode()==200 && JSON.readTree(response.body()).valueStream().anyMatch(h->doc.getKey().equals(h.path("document").path("url").asString())),"public search");
            var hits=search.searchPublic(doc.getValue());
            require(generation.equals(hits.indexId()) && !hits.keyword().isEmpty() && !hits.semantic().isEmpty()
                    && evidence.read(hits).stream().anyMatch(e->e.source().url().equals(doc.getKey())),"hybrid evidence");
        }
        System.out.printf("VERIFIED public and guidance search for %d editions; citation and permission for %d chunks%n",
                titles.size(), members.size());
    }

    private static void require(boolean ok,String check) {
        if(!ok) throw new AssertionError(check);
    }
}
