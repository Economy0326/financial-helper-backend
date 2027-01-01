package com.financialhelper.retrieval;

import com.financialhelper.FinancialHelperBackendApplication;
import com.financialhelper.account.*;
import com.financialhelper.source.*;
import org.flywaydb.core.Flyway;
import org.jsoup.Jsoup;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;

/** Driven by a fresh local PostgreSQL cluster and a real loopback runtime. No application endpoint. */
public final class DocumentHybridScenario {
    private final ApplicationContext app;
    private final JdbcTemplate db;
    private final DocumentHybridSearch search;
    private final DocumentUsageReviewService rights;
    private final Map<UUID,String> labels=new HashMap<>();
    private final Map<String,TextOnlySourceRegistrationService.FetchedRegistration> inputs=new HashMap<>();
    private static final DocumentChunkRegistrationService.Permission GRANT=new DocumentChunkRegistrationService.Permission(
            "https://fsc.go.kr/synthetic-permission","합성 문서 저장 검토",true,true,true);

    private DocumentHybridScenario(ApplicationContext app) {
        this.app=app;
        db=app.getBean(JdbcTemplate.class);
        search=app.getBean(DocumentHybridSearch.class);
        rights=app.getBean(DocumentUsageReviewService.class);
    }

    static void verifyIsolation() throws Exception {
        // Check the fresh cluster before Spring can run Flyway.
        String expected=System.getenv("VERIFY_DB");
        String url=System.getenv("SPRING_DATASOURCE_URL");
        if (expected==null || !expected.matches("fh_doc_[0-9a-f]{16}") || url==null ||
                !url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/"+expected)) throw new IllegalStateException("Isolation required");
        try(var conn=java.sql.DriverManager.getConnection(url,System.getenv("SPRING_DATASOURCE_USERNAME"),System.getenv("SPRING_DATASOURCE_PASSWORD"));
            var stmt=conn.createStatement();var rs=stmt.executeQuery("select current_database(),current_setting('data_directory')")) {
            check(rs.next() && expected.equals(rs.getString(1)) && Path.of(rs.getString(2)).toRealPath()
                    .equals(Path.of(System.getenv("VERIFY_DATA")).toRealPath()),"cluster identity");
        }
    }

    public static void main(String[] args) throws Exception {
        verifyIsolation();
        try(var peer="1".equals(System.getenv("VERIFY_DOCUMENT_RAG")) ? new DocumentRagLoopback() : null) {
            var options=new ArrayList<>(List.of(args));
            if (peer!=null) {
                options.remove("--app.rag.enabled=false");
                options.addAll(List.of("--app.rag.enabled=true","--app.rag.public-consultations-enabled=true",
                        "--app.rag.responses-endpoint="+peer.endpoint().resolve("/v1/responses"),"--app.rag.api-key=fixture"));
                if (!"1".equals(System.getenv("VERIFY_RESPONSES_SESSION"))) {
                    options.addAll(List.of("--app.rag.historical-chat-fixture=true","--app.rag.endpoint="+peer.endpoint(),
                            "--app.rag.model=fixture"));
                }
                if ("1".equals(System.getenv("VERIFY_LOAD"))) {
                    options.add("--app.rag.guidance-generation-model="+GuidancePricing.GENERATOR);
                    // Match application-local.yml and application-prod.yml for pool occupancy measurements.
                    options.add("--spring.jpa.open-in-view=false");
                    if ("1".equals(System.getenv("VERIFY_DEADLINES")))
                        options.add("--app.rag.guidance-turn-timeout=42s");
                }
            }
            try(var ctx=SpringApplication.run(FinancialHelperBackendApplication.class,options.toArray(String[]::new))) {
            ctx.getBean(Flyway.class).validate();
            new DocumentHybridScenario(ctx).run(peer);
            }
        } finally { SecurityContextHolder.clearContext(); }
    }

    private void run(DocumentRagLoopback peer) throws Exception {
        if (peer!=null) db.update("update guidance_budget_policy set daily_nano_usd=100000000000,monthly_nano_usd=100000000000,concurrent_turns=8 where singleton");
        var account=app.getBean(AccountSessionService.class).createSession(AccountProvider.NAVER,UUID.randomUUID().toString(),"시연").account();
        db.update("insert into source_reviewer_grant(account_id,granted_by) values (?,'synthetic')",account.getId());
        var principal=new AccountPrincipal(account.getId(),AccountProvider.NAVER,"synthetic");
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal,null,List.of()));
        var names=List.of("01-bridge","02-harbor","03-orbit","04-forest","05-lamp","06-wave");
        for (String name:names) register(name,name,true);
        register("07-private","05-lamp",false);
        boolean pairedStudy = "6-A".equals(System.getenv("QUALITY_PROTOCOL"));
        if (pairedStudy) register("08-reed","08-reed",false);
        check(count("select count(*) from eligible_document_search_chunk")==19,"eligible");
        check(count("select count(*) from document_search_pointer where singleton and active_id is null")==1,"no published index before build");
        check(count("select count(*) from document_search_member")==0,"before build");
        UUID first=search.rebuild();
        check(count("select count(*) from document_search_member")==19,"build membership");
        Set<UUID> expectedIds=new HashSet<>();
        labels.forEach((id,label)->{ if (!label.startsWith("07:") && !label.startsWith("08:")) expectedIds.add(id); });
        check(expectedIds.equals(new HashSet<>(db.queryForList(
                "select chunk_id from document_search_member where index_id=?",UUID.class,first))),"exact eligible UUID set");
        if (peer!=null) {
            for (String name:names) ragRights(name,true,true);
            if (System.getenv("GUIDANCE_PROTOCOL") != null) {
                register("08-reed","08-reed",true);
                ragRights("08-reed",true,true);
                for (var name:inputs.keySet()) if (!name.equals("07-private"))
                    db.update("insert into public_document_version values(?)",activeDocument(inputs.get(name)));
                var generation=search.rebuild();
                var members=new HashSet<>(db.queryForList("select chunk_id from document_search_member where index_id=?",UUID.class,generation));
                labels.forEach((id,label) -> { if(label.startsWith("08:")) expectedIds.add(id); });
                check(members.equals(expectedIds) && count("select count(*) from public_document_version")==7,"frozen synthetic corpus");
                new GuidanceStudy(app,peer).run();
                return;
            }
            if (System.getenv("QUALITY_CASES") != null) {
                new DocumentQualityRun(app, peer, labels).run(() -> {
                    ragRights("08-reed",true,true);
                    var expanded=search.rebuild();
                    var members=db.queryForList("select chunk_id from document_search_member where index_id=?",UUID.class,expanded);
                    labels.forEach((id,label)->{ if(label.startsWith("08:")) expectedIds.add(id); });
                    check(expectedIds.equals(new HashSet<>(members)),"independent corpus membership");
                });
                return;
            }
            var security=SecurityContextHolder.getContext();
            var api=new GuidanceApiScenario(app,peer);
            if ("1".equals(System.getenv("VERIFY_RESPONSES_SESSION"))) {
                for (String name:names) db.update("insert into public_document_version values(?)",activeDocument(inputs.get(name)));
                api.countedSession();
                return;
            }
            if ("1".equals(System.getenv("VERIFY_LOAD"))) {
                for (String name:names) db.update("insert into public_document_version values(?)",activeDocument(inputs.get(name)));
                var scenario=new GuidanceLoadScenario(app,api,peer);
                if ("1".equals(System.getenv("VERIFY_DEADLINES"))) scenario.deadlines();
                else scenario.run();
                return;
            }
            api.emptyAndQuota();
            for (String name:names) db.update("insert into public_document_version values(?)",activeDocument(inputs.get(name)));
            verifyDisabledEvidence();
            api.published(() -> ragRights("01-bridge",false,false),() -> ragRights("01-bridge",true,true));
            api.deadlinesAndSearchFailure();
            GuidanceRestartProbe.test(app);
            GuidanceSessionScenario.run(app,peer,() -> ragRights("01-bridge",false,false),
                    () -> ragRights("01-bridge",true,true));
            var scenario=new DocumentRagScenario(app,peer,labels);
            scenario.run(resource("search-cases.tsv"), () -> {
                SecurityContextHolder.setContext(security);
                try { ragRights("01-bridge",false,false); }
                finally { SecurityContextHolder.clearContext(); }
            }, () -> {
                SecurityContextHolder.setContext(security);
                try {
                    var original=inputs.get("01-bridge");
                    var changed=new TextOnlySourceRegistrationService.FetchedRegistration(original.snapshot(),
                            original.html().replace("서류를 준비합니다","바뀐 양식을 준비합니다"),original.title(),original.publishedAt());
                    app.getBean(DocumentChunkRegistrationService.class).register(changed,GRANT,activeDocument(original));
                } finally { SecurityContextHolder.clearContext(); }
            }, () -> ragRights("01-bridge",true,true), () -> {
                ragRights("01-bridge",false,false);
                ragRights("02-harbor",true,false);
            });
            allow(activeDocument(inputs.get("01-bridge")),true);
            db.update("insert into public_document_version values(?)",activeDocument(inputs.get("01-bridge")));
            for (int n=10;n<15;n++) {
                String alias=n+"-catalog";
                register(alias,"05-lamp",true);
                db.update("insert into public_document_version values(?)",activeDocument(inputs.get(alias)));
            }
            search.rebuild();
            api.pages();
            return;
        }
        evaluate();
        Path manifest=Path.of(System.getenv("VERIFY_DATA")).toRealPath().getParent()
                .resolve("indexes").resolve(first.toString()).resolve("manifest.json");
        byte[] saved=Files.readAllBytes(manifest);
        var json=app.getBean(JsonMapper.class);
        var altered=(tools.jackson.databind.node.ObjectNode)json.readTree(saved);
        altered.put("corpusSnapshotSha256","0".repeat(64));
        try {
            Files.writeString(manifest,json.writeValueAsString(altered));
            search.search("모래항",5);
            throw new AssertionError("changed manifest served");
        } catch (KureRuntimeException expected) {
            check(expected.getMessage().contains("artifact"),"disk manifest mismatch");
        } finally {
            Files.write(manifest,saved);
        }
        // Change the source after physical construction, as the derived FTS rows are staged.
        db.execute("""
                CREATE FUNCTION fixture_disable_source() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN UPDATE source_registry SET enabled=false WHERE canonical_url='https://fsc.go.kr/synthetic/06-wave';
                RETURN NULL; END $$
                """);
        db.execute("CREATE TRIGGER fixture_disable AFTER INSERT ON document_search_member FOR EACH STATEMENT EXECUTE FUNCTION fixture_disable_source()");
        try {
            search.rebuild();
            throw new AssertionError("Changed corpus was activated");
        } catch (IllegalStateException expected) {
            check(expected.getMessage().contains("corpus changed"),"build rejected for corpus drift");
        } finally {
            db.execute("DROP TRIGGER fixture_disable ON document_search_member");
            db.execute("DROP FUNCTION fixture_disable_source()");
        }
        var retained=search.search("모래항",100);
        check(first.equals(retained.indexId()) && !retained.passages().isEmpty() &&
                retained.passages().stream().noneMatch(p->p.url().endsWith("06-wave")),"failed build retains only valid members");
        db.update("UPDATE source_registry SET enabled=true WHERE canonical_url='https://fsc.go.kr/synthetic/06-wave'");
        var original=inputs.get("01-bridge");
        UUID old=activeDocument(original);
        var update=new TextOnlySourceRegistrationService.FetchedRegistration(original.snapshot(),original.html()
                .replace("서류를 준비합니다","바뀐 양식을 준비합니다"),original.title(),original.publishedAt());
        var v2=app.getBean(DocumentChunkRegistrationService.class).register(update,GRANT,old);
        allow(v2.documentId(),true);
        var before=search.search("접수 내역",100);
        check(before.passages().stream().noneMatch(p -> p.documentId().equals(old)||p.documentId().equals(v2.documentId())),"pending replacement");
        // The hook changes only the timing: both queries, builds, FTS and swaps are real.
        var model=app.getBean(KureRuntimeProperties.class);
        var switching=new KureRuntimeHttpClient(model,json) {
            @Override public KureRuntimeQueryResult query(KureRuntimeQueryRequest request) {
                var hits=super.query(request);
                if (first.equals(request.generationId())) search.rebuild();
                return hits;
            }
        };
        var racing=new DocumentHybridSearch(app.getBean(DocumentSearchCorpus.class),db,switching,model,
                app.getBean(SourceChunkTokenizer.class),app.getBean(SourceChunkingProperties.class),
                app.getBean(SourceReviewerService.class),json,app.getBean(org.springframework.transaction.PlatformTransactionManager.class),
                app.getBean(DocumentIndexBuilds.class));
        var after=racing.search("바뀐 양식",100);
        UUID second=after.indexId();
        check(!second.equals(first) && after.passages().stream()
                .anyMatch(p->p.documentId().equals(v2.documentId())),"replacement indexed");
        allow(v2.documentId(),false);
        check(search.search("바뀐 양식",100).passages().stream().noneMatch(p -> p.documentId().equals(v2.documentId())),"withdrawn");
        check(count("select count(*) from retired_document_search_index")==2,"retirement receipts");
        Path sync=Path.of(System.getenv("VERIFY_SYNC"));
        Files.writeString(sync.resolve("restart"),first+"\t"+db.queryForObject("select corpus_sha256 from retired_document_search_index where id=?",String.class,first));
        for(int i=0;i<240 && !Files.exists(sync.resolve("restarted"));i++) Thread.sleep(1000);
        check(Files.exists(sync.resolve("restarted")),"runtime restart");
        check(search.search("모래항",10).indexId().equals(second),"reloaded active index");
        System.out.println("VERIFIED failed build / source disabled / replacement / withdrawal / restart");
    }

    private void verifyDisabledEvidence() {
        var reader=app.getBean(DocumentRagEvidence.class);
        var entry=reader.read(search.searchPublic("접수 내역")).getFirst();
        var basis=List.of(reader.reference(entry));
        var catalog=app.getBean(PublicDocumentCatalog.class);
        check(catalog.current(basis),"published evidence before disable");
        var tx=new org.springframework.transaction.support.TransactionTemplate(
                app.getBean(org.springframework.transaction.PlatformTransactionManager.class));
        tx.executeWithoutResult(status -> {
            check(db.update("update source_registry set enabled=false where id=(select source_registry_id from source_document where id=?)",
                    entry.source().documentId())==1,"disable fixture source");
            check(!catalog.current(basis),"prior guidance evidence after disable");
            status.setRollbackOnly();
        });
        check(catalog.current(basis),"restored fixture");
        System.out.println("VERIFIED disabled source cannot supply previously selected guidance evidence");
    }

    private void register(String alias,String fixture,boolean permission) throws Exception {
        String html=resource(fixture+".html");
        var doc=Jsoup.parse(html);
        // Private and pagination fixtures need distinct editions to reach the rights and catalog checks.
        if (!alias.equals(fixture)) {
            Objects.requireNonNull(doc.selectFirst(".body .cont")).appendElement("p").text("회귀 검증 자료 " + alias);
            html=doc.outerHtml();
        }
        var source=app.getBean(TextOnlySourceRegistrationService.class).registerCandidate("fsc.go.kr","https://fsc.go.kr/synthetic/"+alias);
        var registry=app.getBean(SourceRegistryRepository.class).findById(source.registryId()).orElseThrow();
        var input=new TextOnlySourceRegistrationService.FetchedRegistration(SourceIngestionData.Snapshot.from(registry),
                html,doc.title(),LocalDate.parse(doc.selectFirst("time").attr("datetime")));
        inputs.put(alias,input);
        var result=app.getBean(DocumentChunkRegistrationService.class).register(input,GRANT,null);
        db.query("select id,sequence from source_chunk where source_document_id=?",rs -> {
            labels.put(rs.getObject(1,UUID.class),alias.substring(0,2)+":"+rs.getInt(2));
        },result.documentId());
        if(permission) allow(result.documentId(),true);
    }

    private void ragRights(String alias,boolean excerpt,boolean external) {
        UUID id=activeDocument(inputs.get(alias));
        allow(id,false);
        var scopes=new ArrayList<>(List.of("STORE","EXTRACT","REVIEW","SEARCH"));
        if(excerpt) scopes.add("EXCERPT");
        if(external) scopes.add("EXTERNAL_AI");
        String hash=db.queryForObject("select raw_sha256 from source_document where id=?",String.class,id);
        var last=rights.usageReviews(id,hash).getFirst();
        rights.decideUsage(id,hash,last.documentVersion(),GRANT.basisUrl(),scopes,true,true,"ALLOWED","합성 전송 권한",last.id());
    }

    private void allow(UUID id,boolean allowed) {
        String hash=db.queryForObject("select raw_sha256 from source_document where id=?",String.class,id);
        var last=rights.usageReviews(id,hash).getFirst();
        rights.decideUsage(id,hash,last.documentVersion(),GRANT.basisUrl(),
                allowed?List.of("STORE","EXTRACT","REVIEW","SEARCH"):List.of(),true,true,
                allowed?"ALLOWED":"HOLD","시연 검색 자격",last.id());
    }

    private record EvaluationRow(String split, String question, String expected, List<String> kure, List<String> fts,
            List<String> rrf, List<String> old, List<Double> milliseconds, double hybridWallMs,
            List<String> andWithContext, List<String> orOnLegacyVector) {}

    private void evaluate() throws Exception {
        List<EvaluationRow> rows=new ArrayList<>();
        Map<String,Object> passages=new TreeMap<>();
        for(String line:resource("search-cases.tsv").lines().skip(1).toList()) {
            String[] c=line.split("\t");
            long wallStart=System.nanoTime();
            var result=search.search(c[1],100);
            double wallMs=(System.nanoTime()-wallStart)/1e6;
            long start=System.nanoTime();
            List<UUID> baseline=oldFts(c[1],false);
            if (baseline.isEmpty()) {
                String prefix = historicalPrefixAnd(c[1]);
                if (prefix != null) baseline = oldFts(prefix, true);
            }
            long oldTime=System.nanoTime()-start;
            rows.add(new EvaluationRow(c[0],c[1],c[2],names(result.semantic()),names(result.keyword()),
                    names(result.passages().stream().map(DocumentHybridSearch.Passage::chunkId).toList()),
                    names(baseline),List.of(result.semanticNanos()/1e6,oldTime/1e6,result.keywordNanos()/1e6,
                    result.fusionNanos()/1e6),wallMs,names(legacyQueryWithContext(c[1])),names(orOnLegacyVector(c[1]))));
            for(var p:result.passages()) passages.put(labels.get(p.chunkId()),p);
        }
        check(passages.size()==19,"all document UUIDs");
        var table=(DocumentHybridSearch.Passage)passages.get("04:3");
        check(table.searchText().contains("단위") && table.searchText().contains("점수") && table.searchText().contains("※"),"table context");
        var output=Path.of(System.getenv("VERIFY_REPORT"));
        var diagnostic=db.queryForMap("""
                SELECT websearch_to_tsquery('simple','모래항에서 우대 대상의 한도는 얼마인가요?')::text AS old_query,
                       to_tsvector('simple','모래항에서 우대 대상의 한도는 얼마인가요?')::text AS tokens,
                       (SELECT count(*) FROM eligible_document_search_chunk) AS eligible,
                       (SELECT count(*) FROM document_search_member m JOIN document_search_pointer p ON p.active_id=m.index_id
                        WHERE p.singleton) AS active_members
                """);
        Files.writeString(output,app.getBean(JsonMapper.class).writerWithDefaultPrettyPrinter()
                .writeValueAsString(Map.of("queries",rows,"passages",passages,"ftsDiagnostic",diagnostic)));
        System.out.println("VERIFIED real search / UUIDs / table context / evaluation");
    }

    // Reproduce the historical AND comparison in evaluation traces.
    static String historicalPrefixAnd(String question) {
        Set<String> questionWords = Set.of("얼마", "얼마인가요", "얼마입니까", "얼마예요", "어떻게");
        var terms = Arrays.stream(question.split("[^\\p{L}\\p{N}]+"))
                .filter(word -> !word.isBlank() && !questionWords.contains(word))
                .map(word -> word.replaceFirst("(에서도|에게도|으로는|에는|에도|에서|으로|에게|이나|이나요|은|는|이|가|을|를|의|에|도)$", ""))
                .filter(word -> word.codePointCount(0, word.length()) >= 2)
                .distinct().toList();
        if (terms.size() < 2) return null;
        return terms.stream().map(word -> word + ":*").collect(java.util.stream.Collectors.joining(" & "));
    }

    private List<UUID> oldFts(String q,boolean prefix) {
        String parser=prefix?"to_tsquery":"websearch_to_tsquery";
        return db.query("select c.id from source_chunk c join document_search_member m on m.chunk_id=c.id, "
                +parser+"('simple',?) q where c.keyword_search_vector @@ q order by ts_rank_cd(c.keyword_search_vector,q) desc,c.id",
                (rs,n)->rs.getObject(1,UUID.class),q);
    }
    private List<UUID> legacyQueryWithContext(String question) {
        String sql="select chunk_id from document_search_member, %s('simple',?) q where keywords @@ q order by ts_rank_cd(keywords,q) desc,chunk_id";
        var hits=db.query(sql.formatted("websearch_to_tsquery"),(r,n)->r.getObject(1,UUID.class),question);
        String prefix=historicalPrefixAnd(question);
        return !hits.isEmpty() || prefix==null ? hits
                : db.query(sql.formatted("to_tsquery"),(r,n)->r.getObject(1,UUID.class),prefix);
    }
    private List<UUID> orOnLegacyVector(String question) {
        String query=DocumentSearchCorpus.prefixOr(question);
        if(query.isEmpty()) return List.of();
        return db.query("""
                select c.id from source_chunk c join document_search_member m on m.chunk_id=c.id,to_tsquery('simple',?) q
                where c.keyword_search_vector @@ q order by ts_rank(c.keyword_search_vector,q) desc,c.id
                """,(r,n)->r.getObject(1,UUID.class),query);
    }
    private List<String> names(List<UUID> ids) { return ids.stream().map(labels::get).toList(); }
    private int count(String sql) { return db.queryForObject(sql,Integer.class); }
    private UUID activeDocument(TextOnlySourceRegistrationService.FetchedRegistration input) {
        return db.queryForObject("select id from source_document where source_registry_id=? and status='ACTIVE'",
                UUID.class,input.snapshot().sourceRegistryId());
    }
    private static String resource(String name) throws Exception {
        try(var in=Objects.requireNonNull(DocumentHybridScenario.class.getResourceAsStream("/document-chunks/"+name))) {
            return new String(in.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
        }
    }
    private static void check(boolean condition,String what) { if(!condition) throw new AssertionError(what); }
}
