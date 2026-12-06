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
        var grant=review(doc,"ALLOWED",List.of("STORE","EXTRACT","REVIEW","SEARCH"));
        call(path+"rights",grant,204);call(path+"rights",grant,409);
        call(path+"publish",Map.of("revision",row().get("revision").asLong()),204);
        check(row().get("searchable").asBoolean(),"published with live index");
        var hits=call("official-documents/search",Map.of("question","접수 내역"),200);
        check(hits.size()==1 && hits.get(0).get("excerpts").isEmpty(),"SEARCH without EXCERPT");
        call(path+"rights",review(row(),"HOLD",List.of()),204);
        check(!row().get("searchable").asBoolean() && call("official-documents/search",Map.of("question","접수 내역"),200).isEmpty(),"revoked from live search");
        call(path+"collect",Map.of("revision",row().get("revision").asLong(),"permission",permission),409);
        check(fetched.get()==4,"revoked document not fetched");
        call(path+"disable",Map.of("revision",row().get("revision").asLong()),204);
        check(!row().get("enabled").asBoolean() && db.queryForObject("select count(*) from source_document_claim",Integer.class)==0,"disabled without claim workflow");
        System.out.println("VERIFIED reviewer authorization, registered URL, explicit rights, failed extraction and retry, unchanged version, real Hybrid publication, revocation and deactivation");
    }
    private static void check(boolean ok,String label) { if(!ok) throw new AssertionError(label); }
}
