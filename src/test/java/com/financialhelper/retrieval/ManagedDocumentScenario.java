package com.financialhelper.retrieval;

import com.financialhelper.FinancialHelperBackendApplication;
import com.financialhelper.account.*;
import com.financialhelper.source.*;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Native integration with a synthetic origin, real PostgreSQL, KURE and a private PLAID directory. */
public class ManagedDocumentScenario {
    private static final String PATH="source-review/managed-documents";
    private static final String URL="https://www.fsc.go.kr/no010101/999999999";
    private static final String BASIS="https://www.fsc.go.kr/synthetic-permission";
    private final JsonMapper json=new JsonMapper();
    private final HttpClient http=HttpClient.newHttpClient();
    private final URI base;
    private final String cookie, csrf;
    private final JdbcTemplate db;
    private final UUID account;
    private final AtomicInteger fetched;
    private final ManagedDocumentService management;
    private final DocumentIndexBuilds builds;
    private final int kurePort;
    private final DocumentRagEvidence evidence;
    private final DocumentHybridSearch search;
    private static final AtomicInteger revision=new AtomicInteger();
    private static boolean offline;
    private final Map<String,Object> permission=Map.of("storageAndExtractionApproved",true,"privacyReviewed",true,
            "thirdPartyReviewed",true,"basisUrl",BASIS,"reason","합성 이용 범위 검토");

    public static void main(String[] args) throws Exception {
        DocumentHybridScenario.verifyIsolation();
        var fetched=new AtomicInteger();
        var application=new SpringApplication(FinancialHelperBackendApplication.class);
        byte[] fixture;
        try(var stream=ManagedDocumentScenario.class.getResourceAsStream("/document-chunks/01-bridge.html")) {
            fixture=Objects.requireNonNull(stream).readAllBytes();
        }
        application.addInitializers(ctx -> ctx.addBeanFactoryPostProcessor(factory -> {
            var beans=(DefaultListableBeanFactory)factory;
            beans.removeBeanDefinition("pinnedOfficialSourceContentFetcher");
            beans.registerBeanDefinition("pinnedOfficialSourceContentFetcher",new RootBeanDefinition(SourceContentFetcher.class,
                    () -> (SourceContentFetcher) source -> {
                        check(!TransactionSynchronizationManager.isActualTransactionActive() && URL.equals(source.canonicalUrl()),"registered fetch outside transaction");
                        String extra="<p>이 문서는 화면과 검색 흐름을 확인하기 위한 안내문입니다. 세부 설명과 예외를 함께 검토합니다.</p>".repeat(5);
                        int attempt=fetched.incrementAndGet();
                        if(offline) throw new SourceIngestionException("SOURCE_HTTP_ERROR","synthetic unavailable",503);
                        if(revision.get()>0) extra+="<p>확인된 판본 "+revision.get()+"의 합성 변경 안내입니다.</p>";
                        if(attempt>=4) extra+="<p>새 판본에서 문서 안내가 변경되었습니다.</p>";
                        String html=new String(fixture,StandardCharsets.UTF_8).replace("</ol>","</ol>"+extra+
                                (attempt==1?"<iframe></iframe>":""));
                        return new SourceIngestionData.Fetched(URL,"text/html",null,null,html.getBytes(StandardCharsets.UTF_8),OffsetDateTime.now(),200);
                    }));
        }));
        try(var app=application.run(args)) {new ManagedDocumentScenario(app,fetched).run();}
    }

    ManagedDocumentScenario(ApplicationContext app,AtomicInteger fetched) throws Exception {
        this.fetched=fetched;
        management=app.getBean(ManagedDocumentService.class);
        builds=app.getBean(DocumentIndexBuilds.class);
        kurePort=URI.create(app.getBean(KureRuntimeProperties.class).endpoint()).getPort();
        evidence=app.getBean(DocumentRagEvidence.class);
        search=app.getBean(DocumentHybridSearch.class);
        db=app.getBean(JdbcTemplate.class);
        var session=app.getBean(AccountSessionService.class).createSession(AccountProvider.NAVER,UUID.randomUUID().toString(),"시연");
        account=session.account().getId();
        base=URI.create("http://127.0.0.1:"+app.getEnvironment().getRequiredProperty("local.server.port")+"/api/v1/");
        csrf=http.send(HttpRequest.newBuilder(base.resolve("session")).GET().build(),HttpResponse.BodyHandlers.discarding())
                .headers().firstValue("X-XSRF-TOKEN").orElseThrow();
        cookie=app.getBean(AccountProperties.class).cookieName()+"="+session.rawToken()+"; XSRF-TOKEN="+csrf;
    }

    private JsonNode call(String path,Object input,int status) throws Exception {
        var req=HttpRequest.newBuilder(base.resolve(path)).header("Cookie",cookie);
        if(input==null) req.GET(); else req.header("X-XSRF-TOKEN",csrf).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(input)));
        var result=http.send(req.build(),HttpResponse.BodyHandlers.ofByteArray());
        check(result.statusCode()==status,"expected "+status+" received "+result.statusCode()+" for "+path);
        return result.body().length==0?null:json.readTree(result.body());
    }
    private JsonNode row() throws Exception {return call(PATH,null,200).get("items").get(0);}
    private Map<String,Object> review(JsonNode row,String decision,List<String> scopes) {
        return Map.of("revision",row.get("revision").asLong(),"documentId",row.get("documentId").asString(),
                "reviewId",row.get("reviewId").asString(),"decision",decision,"basisUrl",BASIS,"scopes",scopes,
                "privacyReviewed",true,"thirdPartyReviewed",true,"reason","합성 이용 범위 검토");
    }
    private void due() {
        db.update("update managed_official_document set last_attempt_day=null");
        management.checkDaily();
    }
    private String index() {
        return db.queryForObject("select active_id::text from document_search_pointer",String.class);
    }
    private void run() throws Exception {
        check(http.send(HttpRequest.newBuilder(base.resolve(PATH)).GET().build(),HttpResponse.BodyHandlers.discarding()).statusCode()==403,"login gate");
        call(PATH,null,403);
        db.update("insert into source_reviewer_grant(account_id,granted_by) values (?,'synthetic')",account);
        call(PATH,Map.of("url","https://www.fsc.go.kr/"),409);
        var id=call(PATH,Map.of("url",URL),200).asString();
        check(id.equals(call(PATH,Map.of("url",URL),200).asString()) && fetched.get()==0,"dedup candidate before fetch");
        String path=PATH+"/"+id+"/";
        call(path+"collect",Map.of("revision",0,"permission",Map.of()),400);
        var unchecked=new HashMap<>(permission);
        unchecked.put("storageAndExtractionApproved",false);
        call(path+"collect",Map.of("revision",0,"permission",unchecked),409);
        check(fetched.get()==0,"no fetch without permission");
        call(path+"collect",Map.of("revision",0,"permission",permission),409);
        check(row().get("error").asString().equals("DOCUMENT_STRUCTURE_UNSUPPORTED") && row().get("documentId").isNull(),"failed registration retained for retry");
        call(path+"collect",Map.of("revision",1,"permission",permission),204);
        var doc=row();
        check(doc.get("version").asInt()==1 && !doc.get("searchable").asBoolean() && !doc.get("checkedAt").isNull(),"storage separate from publication");
        call(path+"collect",Map.of("revision",2,"permission",permission),204);
        doc=row();
        check(doc.get("version").asInt()==1 && doc.get("changedAt").isNull(),"unchanged content recheck");
        var priorId=doc.get("documentId").asString();
        call(path+"collect",Map.of("revision",doc.get("revision").asLong(),"permission",permission),204);
        doc=row();
        check(doc.get("version").asInt()==2 && !doc.get("changedAt").isNull() && !priorId.equals(doc.get("documentId").asString())
                && !doc.get("searchable").asBoolean(),"changed content creates a new unpublished version");
        var grant=new HashMap<>(review(doc,"ALLOWED",List.of("STORE","EXTRACT","REVIEW","SEARCH")));
        grant.put("futureVersions",true);
        call(path+"rights",grant,204);call(path+"rights",grant,409);
        call(path+"publish",Map.of("revision",row().get("revision").asLong()),204);
        check(row().get("searchable").asBoolean(),"published with live index");
        var hits=call("official-documents/search",Map.of("question","접수 내역"),200);
        check(hits.size()==1 && hits.get(0).get("excerpts").isEmpty(),"SEARCH without EXCERPT");
        var publicRows=call("official-documents",null,200).get("documents");
        check(publicRows.size()==1 && !publicRows.get(0).get("lastChecked").isNull(),"catalog last successful date");
        var syntheticRights=new HashMap<>(review(row(),"ALLOWED",List.of("STORE","EXTRACT","REVIEW","SEARCH","EXCERPT","EXTERNAL_AI")));
        syntheticRights.put("futureVersions",true);
        call(path+"rights",syntheticRights,204);
        call(path+"publish",Map.of("revision",row().get("revision").asLong()),204);
        var passages=search.searchPublic("접수 내역");
        var references=evidence.read(passages).stream().map(evidence::reference).toList();
        check(!references.isEmpty() && evidence.current(references),"synthetic evidence valid before hold");
        var firstIndex=index();
        if (Boolean.getBoolean("fixture.audit.transactions")) {
            IndexTransactionProbe.run(db,management,UUID.fromString(id),account,row().get("revision").asLong(),kurePort,builds);
            firstIndex=index();
        }
        due();
        int count=fetched.get();
        management.checkDaily();
        check(fetched.get()==count && index().equals(firstIndex) && row().get("version").asInt()==2,"unchanged daily no rebuild or duplicate fetch");
        offline=true;
        var lastGood=row().get("checkedAt");
        due();
        check(lastGood.equals(row().get("checkedAt")) && row().get("searchable").asBoolean(),"temporary outage preserves last success");
        db.update("update source_document set last_checked_at=clock_timestamp()-interval '73 hours' where status='ACTIVE'");
        check(call("official-documents",null,200).get("documents").isEmpty()
            && !evidence.current(references) && evidence.read(passages).isEmpty(),"stale listing and in-flight guidance suppressed");
        offline=false;
        due();
        check(row().get("searchable").asBoolean() && index().equals(firstIndex),"identical source recovers freshness");

        revision.incrementAndGet();
        db.execute("create function fixture_fail() returns trigger language plpgsql as 'begin raise exception ''fixture failure''; end'");
        db.execute("create trigger fixture_fail before insert on source_document for each row execute function fixture_fail()");
        due();
        check(row().get("held").asBoolean() && !row().get("searchable").asBoolean()
            && !evidence.current(references) && call("official-documents/search",Map.of("question","접수 내역"),200).isEmpty(),"known change held on preparation failure");
        db.execute("drop trigger fixture_fail on source_document");
        db.execute("create trigger fixture_fail before insert on public_document_version for each row execute function fixture_fail()");
        due();
        check(row().get("version").asInt()==3 && !row().get("searchable").asBoolean() && firstIndex.equals(index()),"failed activation leaves pointer intact");
        db.execute("drop trigger fixture_fail on public_document_version");
        due();
        check(row().get("version").asInt()==3 && row().get("searchable").asBoolean() && !firstIndex.equals(index()),"unchanged hash retries pending publication");
        if (Boolean.getBoolean("fixture.audit.transactions")) {
            verifyCommittedDisable(id,false);
            reactivate(path);
            verifyCommittedDisable(id,true);
        } else {
            call(path+"disable",Map.of("revision",row().get("revision").asLong()),204);
        }
        count=fetched.get();
        due();
        var inactive=call(PATH+"?inactive=true",null,200).get("items").get(0);
        check(!inactive.get("enabled").asBoolean() && call(PATH,null,200).get("items").isEmpty()
            && call("official-documents",null,200).get("documents").isEmpty() && count==fetched.get(),"inactive excluded from daily check and default lists");
        reactivate(path);
        revision.incrementAndGet();
        due();
        check(row().get("held").asBoolean() && row().get("error").asString().equals("DOCUMENT_CHANGED_RIGHTS_REQUIRED"),"version-only permission stops changed source");
        count=fetched.get();
        due();
        check(count==fetched.get(),"manual review required");
        call(path+"rights",review(row(),"HOLD",List.of()),204);
        call(path+"collect",Map.of("revision",row().get("revision").asLong(),"permission",permission),409);
        check(fetched.get()==count && db.queryForObject("select count(*) from source_document_claim",Integer.class)==0,"revoked source not fetched");
        System.out.println("VERIFIED daily freshness, changed-version hold, failed index switch, same-hash recovery, inactive filters, reviewed reactivation and revocation with PostgreSQL and Hybrid search");
    }
    private void verifyCommittedDisable(String id,boolean publicationFirst) throws Exception {
        var references=evidence.read(search.searchPublic("접수 내역")).stream().map(evidence::reference).toList();
        check(!references.isEmpty() && evidence.current(references),"live guidance evidence before publication race");
        IndexTransactionProbe.raceDisable(db,management,UUID.fromString(id),account,row().get("revision").asLong(),publicationFirst);
        check(!evidence.current(references) && call("official-documents",null,200).get("documents").isEmpty()
                && call("official-documents/search",Map.of("question","접수 내역"),200).isEmpty(),
                "disabled document excluded from catalogue, search and current guidance evidence");
        check(db.queryForObject("select deadlocks from pg_stat_database where datname=current_database()",Long.class)==0L,
                "no database deadlock");
    }

    private void reactivate(String path) throws Exception {
        var inactive=call(PATH+"?inactive=true",null,200).get("items").get(0);
        call(path+"reactivate",Map.of("revision",inactive.get("revision").asLong()),204);
        inactive=call(PATH+"?inactive=true",null,200).get("items").get(0);
        call(path+"collect",Map.of("revision",inactive.get("revision").asLong(),"permission",permission),204);
        inactive=call(PATH+"?inactive=true",null,200).get("items").get(0);
        check(!inactive.get("searchable").asBoolean(),"reactivation requires reviewed publication");
        call(path+"rights",review(inactive,"ALLOWED",List.of("STORE","EXTRACT","REVIEW","SEARCH","EXCERPT","EXTERNAL_AI")),204);
        inactive=call(PATH+"?inactive=true",null,200).get("items").get(0);
        call(path+"publish",Map.of("revision",inactive.get("revision").asLong()),204);
        check(row().get("searchable").asBoolean(),"reactivated after validation");
    }
    private static void check(boolean ok,String label) { if(!ok) throw new AssertionError(label); }
}
