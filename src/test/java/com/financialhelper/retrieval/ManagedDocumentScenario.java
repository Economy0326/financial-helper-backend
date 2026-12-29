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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.FutureTask;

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
    private final DocumentIndexReadiness readiness;
    private final DocumentHybridSearch search;
    private static final AtomicInteger revision=new AtomicInteger();
    private static volatile boolean offline;
    private static final boolean scheduledCheck = "1".equals(System.getenv("VERIFY_SCHEDULED_REFRESH"));
    private static final boolean registrationRace="1".equals(System.getenv("VERIFY_REGISTRATION_RACE"));
    private static final CountDownLatch fetching=new CountDownLatch(1), releaseFetch=new CountDownLatch(1);
    private static final String PDF_PAGE="https://www.fsc.go.kr/po040200/900001";
    private static final String PDF_FILE="https://www.fsc.go.kr/comm/getFile?srvcId=BBSTY1&upperNo=900001&fileTy=ATTACH&fileNo=1";
    private static boolean changedPdf;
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
        byte[] pdf=samplePdf();
        application.addInitializers(ctx -> ctx.addBeanFactoryPostProcessor(factory -> {
            var beans=(DefaultListableBeanFactory)factory;
            beans.removeBeanDefinition("pinnedOfficialSourceContentFetcher");
            beans.registerBeanDefinition("pinnedOfficialSourceContentFetcher",new RootBeanDefinition(SourceContentFetcher.class,
                    () -> (SourceContentFetcher) source -> {
                        check(!TransactionSynchronizationManager.isActualTransactionActive(),"fetch outside transaction");
                        if (PDF_PAGE.equals(source.canonicalUrl()) || PDF_FILE.equals(source.canonicalUrl())) {
                            boolean attachment=PDF_FILE.equals(source.canonicalUrl());
                            byte[] content=attachment ? (changedPdf?Arrays.copyOf(pdf,pdf.length+1):pdf)
                                : (new String(fixture,StandardCharsets.UTF_8)+"<a href='"+PDF_FILE+"'>fixture.pdf</a>").getBytes(StandardCharsets.UTF_8);
                            return new SourceIngestionData.Fetched(source.canonicalUrl(),attachment?"application/pdf":"text/html",
                                    null,null,content,OffsetDateTime.now(),200);
                        }
                        check(
                                (URL.equals(source.canonicalUrl()) || CONFLICT_URLS.contains(source.canonicalUrl())),"registered fetch outside transaction");
                        String extra="<p>이 문서는 화면과 검색 흐름을 확인하기 위한 안내문입니다. 세부 설명과 예외를 함께 검토합니다.</p>".repeat(5);
                        int attempt=fetched.incrementAndGet();
                        if(registrationRace) {
                            fetching.countDown();
                            try { check(releaseFetch.await(60,TimeUnit.SECONDS),"registration race deadline"); }
                            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                        }
                        if(offline) throw new SourceIngestionException("SOURCE_HTTP_ERROR","synthetic unavailable",503);
                        if(revision.get()>0) extra+="<p>확인된 판본 "+revision.get()+"의 합성 변경 안내입니다.</p>";
                        if(attempt>=4 && !scheduledCheck) extra+="<p>새 판본에서 문서 안내가 변경되었습니다.</p>";
                        String html=new String(fixture,StandardCharsets.UTF_8).replace("</ol>","</ol>"+extra+
                                (attempt==1 && !registrationRace && !scheduledCheck?"<iframe></iframe>":""));
                        return new SourceIngestionData.Fetched(source.canonicalUrl(),"text/html",null,null,html.getBytes(StandardCharsets.UTF_8),OffsetDateTime.now(),200);
                    }));
        }));
        try(var app=application.run(args)) {new ManagedDocumentScenario(app,fetched).run();}
        if (scheduledCheck) {
            // The first context ended with an abandoned collection lease. Only startup can
            // fire during this check; the regular cron is scheduled in the distant future.
            var restartArgs = Arrays.stream(args).filter(a -> !a.startsWith("--app.managed-documents.check-cron="))
                    .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
            restartArgs.add("--app.managed-documents.check-cron=0 0 0 29 2 *");
            int before = fetched.get();
            try (var restarted = application.run(restartArgs.toArray(String[]::new))) {
                var db = restarted.getBean(JdbcTemplate.class);
                long until = System.nanoTime() + TimeUnit.MINUTES.toNanos(3);
                while (!Boolean.TRUE.equals(db.queryForObject(
                        "select operation is null and error_code is null from managed_official_document",Boolean.class))) {
                    check(System.nanoTime() < until, "startup recovery deadline");
                    Thread.sleep(250);
                }
                var service = restarted.getBean(ManagedDocumentService.class);
                service.checkDaily();
                service.catchUp();
                check(fetched.get()==before+1,"one source check across restart and cron");
                System.out.println("VERIFIED startup recovered expired lease once, regular tick did not repeat");
            }
        }
    }

    ManagedDocumentScenario(ApplicationContext app,AtomicInteger fetched) throws Exception {
        this.fetched=fetched;
        readiness=app.getBean(DocumentIndexReadiness.class);
        management=app.getBean(ManagedDocumentService.class);
        builds=app.getBean(DocumentIndexBuilds.class);
        kurePort=URI.create(app.getBean(KureRuntimeProperties.class).endpoint()).getPort();
        evidence=app.getBean(DocumentRagEvidence.class);
        search=app.getBean(DocumentHybridSearch.class);
        db=app.getBean(JdbcTemplate.class);
        // On a V76 fixture this also fails if a surviving view still needs the retired table.
        db.execute("drop table if exists public.document_change_observation restrict");
        var scheduled=app.getBean(org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor.class)
                .getScheduledTasks().stream().map(Object::toString).toList();
        check(!scheduled.contains("com.financialhelper.source.DocumentChangeService.checkRegisteredDocuments"),
                "retired Claim observer is not scheduled");
        check(scheduled.contains(GuidanceRetention.class.getName()+".expire"), "retention scheduled without the legacy observer");
        if (!"-".equals(app.getEnvironment().getProperty("app.managed-documents.check-cron"))) {
            check(scheduled.containsAll(List.of(ManagedDocumentService.class.getName()+".checkDaily",
                    DocumentIndexBuilds.class.getName()+".recover")), "refresh and index recovery scheduled");
        }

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
        db.update("update managed_official_document set last_attempt_day=current_date-7");
        management.checkDaily();
    }
    private String index() {
        return db.queryForObject("select active_id::text from document_search_pointer",String.class);
    }
    private Map<String,Object> registration(String url) {
        return Map.of("url",url,"rightsConfirmed",true,"basisUrl",BASIS,"reason","합성 문서의 모든 서비스 이용 용도를 확인함");
    }

    private void run() throws Exception {
        check(readiness.check()==DocumentIndexReadiness.Status.NO_ACTIVE_GENERATION,"empty document index not ready");
        check(http.send(HttpRequest.newBuilder(base.resolve(PATH)).GET().build(),HttpResponse.BodyHandlers.discarding()).statusCode()==403,"login gate");
        call(PATH,null,403);
        call(PATH,registration(URL),403);
        db.update("insert into source_reviewer_grant(account_id,granted_by) values (?,'synthetic')",account);
        if (scheduledCheck) {
            scheduledRefresh();
            return;
        }
        if(registrationRace) {
            checkConcurrentRegistration();
            return;
        }
        String retired = "source-review/document-claims/" + UUID.randomUUID();
        call(retired + "/version-comparison", null, 403);
        call(retired + "/change-decisions", null, 403);
        call(retired + "/change-decisions", Map.of(), 403);
        call(retired + "/prepare", Map.of(), 403);
        call(retired + "/candidate/decision", Map.of(), 403);
        call("source-review/document-claims", null, 403);
        call("source-review/document-claims/batch-ready", Map.of(), 403);
        call("source-review/document-claims/batch-ready/" + UUID.randomUUID() + "/activate", Map.of(), 403);
        call("source-review/deposit/ready", Map.of(), 403);
        call("source-review/information/fixture/ready-candidate", Map.of(), 403);
        call(PATH,registration("https://www.fsc.go.kr/"),409);
        call(PATH,Map.of("url",URL),409);
        var invalid=new HashMap<>(registration(URL));
        invalid.put("rightsConfirmed",false);call(PATH,invalid,409);
        invalid.put("rightsConfirmed",true);invalid.put("basisUrl","");call(PATH,invalid,409);
        invalid.put("basisUrl",BASIS);invalid.put("reason"," ");call(PATH,invalid,409);
        check(fetched.get()==0 && call(PATH,null,200).get("items").isEmpty(),"incomplete rights must not register or fetch");
        // Use an old registry identity with the isolated synthetic origin for the full lifecycle.
        UUID seeded = UUID.fromString("20000000-0000-0000-0000-000000000001");
        check(db.update("update source_registry set canonical_url=?, enabled=true where id=? and source_key=?",
                URL, seeded, "fsc-2026-alert") == 1, "isolated seed exists");
        call(PATH,registration(URL),409);
        var failed=row();
        String id=failed.get("id").asString(), path=PATH+"/"+id+"/";
        check(id.equals(seeded.toString()) && failed.get("error").asString().equals("DOCUMENT_STRUCTURE_UNSUPPORTED")
                && failed.get("documentId").isNull() && !failed.get("searchable").asBoolean(),"failed parse retains only managed candidate");
        int attempts=fetched.get();
        call(path+"collect",Map.of("revision",1,"permission",Map.of()),400);
        for (String required : List.of("storageAndExtractionApproved", "privacyReviewed", "thirdPartyReviewed")) {
            var unchecked = new HashMap<>(permission);
            unchecked.put(required, false);
            call(path+"collect",Map.of("revision",1,"permission",unchecked),409);
            check(fetched.get()==attempts,"no fetch without " + required);
        }
        call(path+"collect",Map.of("revision",1,"permission",permission),204);
        var doc=row();
        call(PATH,registration(URL),409);
        check(doc.equals(row()) && fetched.get()==attempts+1,"duplicate full registration preserves limited rights");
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
        UUID published = UUID.fromString(row().get("documentId").asString());
        db.update("update source_document set search_change_hold=true where id=?", published);
        check(row().get("held").asBoolean() && call("official-documents",null,200).get("documents").isEmpty()
                && search.searchPublic("접수 내역").passages().isEmpty() && !evidence.current(references),
                "version hold suppresses indexed passages and references");
        offline=true;
        due();
        check(row().get("held").asBoolean(), "fetch failure cannot clear version hold");
        offline=false;
        due();
        check(!row().get("held").asBoolean() && row().get("searchable").asBoolean()
                && evidence.current(references), "verified same version clears inherited hold");
        var firstIndex=index();
        check(firstIndex!=null && readiness.check()==DocumentIndexReadiness.Status.READY,
                "published document index passes readiness");
        String publishedManifest=db.queryForObject("SELECT manifest::text FROM document_search_pointer WHERE singleton",String.class);
        db.update("UPDATE document_search_pointer SET manifest=manifest || jsonb_build_object('modelRevision', 'wrong-fixture-revision') WHERE singleton");
        try {
            check(readiness.check()==DocumentIndexReadiness.Status.ARTIFACT_MISMATCH,"mismatched published manifest fails readiness");
        } finally {
            db.update("UPDATE document_search_pointer SET manifest=?::jsonb WHERE singleton",publishedManifest);
        }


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
        int retiredBefore=db.queryForObject("select count(*) from retired_document_search_index",Integer.class);
        due();
        check(db.queryForObject("select count(*) from retired_document_search_index",Integer.class)==retiredBefore+1,
                "ordinary publication failure did not retry");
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
        check(fetched.get()==count && !row().get("searchable").asBoolean(),"revoked source remains unsearchable and is not fetched");
        System.out.println("VERIFIED daily freshness, changed-version hold, failed index switch, same-hash recovery, inactive filters, reviewed reactivation and revocation with PostgreSQL and Hybrid search");
        if (Boolean.getBoolean("fixture.audit.transactions")) verifyConflictRetries();
        else {
            var registered=call(PATH,registration(CONFLICT_URLS.getFirst()),200).asString();
            var added=managed(registered);
            check(added.get("searchable").asBoolean() && !added.get("standing").asBoolean()
                    && BASIS.equals(added.get("basisUrl").asString())
                    && Set.of(added.get("scopes").asString().split(",")).equals(Set.of("STORE","EXTRACT","REVIEW","SEARCH","EXCERPT","EXTERNAL_AI")),
                    "registration published only its reviewed version");
            check(!evidence.read(search.searchPublic("접수 내역")).isEmpty(),"reviewed published evidence available");
            check(db.queryForObject("select count(*) from source_document_usage_review where source_document_id=? and reason=? and reviewer_account_id=?",Integer.class,
                    UUID.fromString(added.get("documentId").asString()),registration(URL).get("reason"),account)==1,"basis reason and reviewer recorded");
            System.out.println("VERIFIED one-step explicit service rights, publication and continued protection for limited versions");
            verifyAttachmentEdition();
        }
    }

    private void checkConcurrentRegistration() throws Exception {
        String url=CONFLICT_URLS.getFirst();
        var first=new FutureTask<>(()->call(PATH,registration(url),200));
        Thread.ofPlatform().start(first);
        try {
            check(fetching.await(60,TimeUnit.SECONDS),"first registration reached source");
            var conflict=call(PATH,registration(url),409);
            check("DOCUMENT_BUSY".equals(conflict.path("error").path("code").asString()),"concurrent registration rejected before second fetch");
            check(call("official-documents",null,200).path("documents").isEmpty(),"in-flight candidate hidden");
        } finally {
            releaseFetch.countDown();
        }
        var completed=managed(first.get(240,TimeUnit.SECONDS).asString());
        check(fetched.get()==1 && completed.path("searchable").asBoolean(),"single fetch and publication");
        check(call(PATH,null,200).path("items").size()==1 && call(PATH+"?page=1",null,200).path("items").isEmpty(),"one managed record");
        check(db.queryForObject("select count(*) from source_document where canonical_url=?",Integer.class,url)==1,"single edition");
        var publicRow=call("official-documents",null,200).path("documents").get(0);
        for(var field:List.of("title","organization","published","url"))
            check(publicRow.path(field).equals(completed.path(field)),"admin and public metadata agree: "+field);
        System.out.println("VERIFIED concurrent registration, unpublished work hidden, one edition, metadata and pagination");
        checkSavedEdition(completed);
    }

    private void checkSavedEdition(JsonNode original) throws Exception {
        var selected=evidence.read(search.searchPublic("접수 내역")).getFirst();
        var quote=selected.model().body().text();
        var citation=GuidanceContract.locate(selected,quote);
        var guide=Map.of("status","FULL","blocks",List.of(Map.of("kind","PARAGRAPH","text","합성 안내","citations",List.of(citation))),"missing",List.of());
        UUID report=UUID.randomUUID();
        // Fixture represents an already saved report. Exercise the product read route around a real edition change.
        db.update("insert into saved_guidance_report(id,account_id,question,guide,basis) values(?,?,?,?::jsonb,?::jsonb)",
                report,account,"합성 확인",json.writeValueAsString(guide),json.writeValueAsString(List.of(evidence.reference(selected))));
        String detail="guidance/reports/"+report;
        var before=call(detail,null,200).path("guide");
        String path=PATH+"/"+original.path("id").asString()+"/";
        revision.incrementAndGet();
        call(path+"collect",Map.of("revision",original.path("revision").asLong(),"permission",permission),204);
        var updated=row();
        check(updated.path("version").asInt()==original.path("version").asInt()+1,"new revision created");
        check(before.equals(call(detail,null,200).path("guide")),"saved historical citation and offsets preserved");
        call(path+"disable",Map.of("revision",updated.path("revision").asLong()),204);
        check(!call(detail,null,409).has("guide") && db.queryForObject("select count(*) from saved_guidance_report where id=?",Integer.class,report)==1,
                "disabled source withholds the guide without deleting its historical record");
        System.out.println("VERIFIED saved report after new edition, original citation and restricted read after deactivation");
    }

    private static byte[] samplePdf() throws java.io.IOException {
        try(var document=new org.apache.pdfbox.pdmodel.PDDocument();var bytes=new java.io.ByteArrayOutputStream()) {
            var page=new org.apache.pdfbox.pdmodel.PDPage();
            document.addPage(page);
            try(var stream=new org.apache.pdfbox.pdmodel.PDPageContentStream(document,page)) {
                stream.beginText();
                stream.setFont(new org.apache.pdfbox.pdmodel.font.PDType1Font(
                        org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA),12);
                stream.newLineAtOffset(50,750);
                stream.showText("Edition verification document. Same page text across binary revisions.");
                stream.newLineAtOffset(0,-18);
                stream.showText("The second line stays visible when only the file bytes change.");
                stream.endText();
            }
            document.save(bytes);
            return bytes.toByteArray();
        }
    }

    private void verifyAttachmentEdition() throws Exception {
        var inspection=Map.of("url",PDF_PAGE,"attachmentUrl",PDF_FILE,"inspectionConfirmed",true,"basisUrl",BASIS,"reason","테스트 파일 검토");
        call(PATH+"/attachments/preview",Map.of("url",PDF_PAGE,"attachmentUrl",PDF_FILE),409);
        var first=call(PATH+"/attachments/preview",inspection,200).get("selection");
        var input=new HashMap<>(registration(PDF_PAGE));
        input.put("attachment",first);
        String id=call(PATH,input,200).asString();
        var original=managed(id);
        check(original.get("searchable").asBoolean() && PDF_FILE.equals(original.get("attachmentUrl").asString()),"PDF provenance");
        call(PATH,registration(PDF_PAGE),409);
        call(PATH,registration(PDF_PAGE+"/"),409);
        changedPdf=true;
        String path=PATH+"/"+id+"/";
        call(path+"collect",Map.of("revision",original.get("revision").asLong(),"permission",permission),409);
        var held=managed(id);
        check(!held.get("searchable").asBoolean() && held.get("held").asBoolean(),"changed attachment suppressed before new review");
        var second=call(PATH+"/attachments/preview",inspection,200).get("selection");
        check(!first.equals(second),"binary digest changed");
        call(path+"collect",Map.of("revision",held.get("revision").asLong(),"permission",permission,"attachment",second),204);
        var updated=managed(id);
        check(updated.get("version").asInt()==original.get("version").asInt()+1
                && !updated.get("documentId").equals(original.get("documentId"))
                && !updated.get("reviewId").equals(original.get("reviewId"))
                && !updated.get("searchable").asBoolean()
                && Set.of(updated.get("scopes").asString().split(",")).equals(Set.of("STORE","EXTRACT","REVIEW")),
                "equal extracted text in changed PDF needs a new edition and fresh search, excerpt and external rights");
        System.out.println("VERIFIED changed PDF bytes, new immutable edition, independent rights and no duplicate HTML registration");
    }

    private void awaitScheduledCollect() throws InterruptedException {
        int before = fetched.get();
        db.update("update managed_official_document set last_attempt_day=current_date-7");
        long until = System.nanoTime() + TimeUnit.MINUTES.toNanos(4);
        while (fetched.get() == before || !Boolean.TRUE.equals(db.queryForObject(
                "select operation is null and last_attempt_day=((now() at time zone 'Asia/Seoul') - interval '3 hours')::date from managed_official_document",
                Boolean.class))) {
            check(System.nanoTime() < until, "automatic refresh deadline");
            Thread.sleep(200);
        }
        System.out.println("VERIFIED scheduled collect committed at " + java.time.Instant.now());
    }

    private void scheduledRefresh() throws Exception {
        String id = call(PATH, registration(CONFLICT_URLS.getFirst()), 200).asString();
        String path = PATH + "/" + id + "/";
        var standing = new HashMap<>(review(row(), "ALLOWED", List.of("STORE","EXTRACT","REVIEW","SEARCH","EXCERPT","EXTERNAL_AI")));
        standing.put("futureVersions", true);
        call(path+"rights",standing,204);
        if (!row().get("searchable").asBoolean()) call(path+"publish",Map.of("revision",row().get("revision").asLong()),204);
        var first = index();
        var version = row().get("version").asInt();
        awaitScheduledCollect();
        check(first != null && first.equals(index()) && version == row().get("version").asInt(), "unchanged generation");
        revision.incrementAndGet();
        awaitScheduledCollect();
        var changed = index();
        check(!first.equals(changed) && row().get("version").asInt() == version+1
                && readiness.check()==DocumentIndexReadiness.Status.READY, "scheduled publication");
        offline = true;
        for (int failures=1; failures<=3; failures++) {
            awaitScheduledCollect();
            check(db.queryForObject("select refresh_failures from managed_official_document",Integer.class)==failures, "retry count");
        }
        int count = fetched.get();
        db.update("update managed_official_document set last_attempt_day=current_date-7");
        Thread.sleep(6500);
        check(count==fetched.get() && changed.equals(index()), "suspended retries");
        offline=false;
        call(PATH+"/"+id+"/disable",Map.of("revision",row().get("revision").asLong()),204);
        db.update("update managed_official_document set last_attempt_day=current_date-7, refresh_failures=0");
        Thread.sleep(6500);
        check(fetched.get()==count && call("official-documents",null,200).get("documents").isEmpty(),"inactive excluded");
        System.out.println("VERIFIED cron unchanged, new edition and generation, three failures, retry suspension and inactive exclusion");
        // Reconstruct an interrupted collection in the isolated fixture for a real context restart.
        db.update("update source_registry set enabled=true where id=?::uuid",id);
        db.update("update managed_official_document set operation='COLLECT',started_at=now()-interval '11 minutes',"
                +"last_attempt_day=((now() at time zone 'Asia/Seoul')-interval '3 hours')::date where registry_id=?::uuid",id);

    }

    private static final List<String> CONFLICT_URLS=List.of(
            "https://www.fsc.go.kr/no010101/999991","https://www.fsc.go.kr/no010101/999992",
            "https://www.fsc.go.kr/no010101/999993","https://www.fsc.go.kr/no010101/999994");

    private JsonNode managed(String id) throws Exception {
        for (var item:call(PATH,null,200).get("items")) if (item.get("id").asString().equals(id)) return item;
        throw new AssertionError("missing active fixture registry");
    }

    private void verifyConflictRetries() throws Exception {
        List<String> ids=new ArrayList<>();
        for (String url:CONFLICT_URLS) {
            String id=call(PATH,registration(url),200).asString();
            ids.add(id);
            String path=PATH+"/"+id+"/";

            var grant=new HashMap<>(review(managed(id),"ALLOWED",List.of("STORE","EXTRACT","REVIEW","SEARCH","EXCERPT","EXTERNAL_AI")));
            grant.put("futureVersions",true);
            call(path+"rights",grant,204);
            call(path+"publish",Map.of("revision",managed(id).get("revision").asLong()),204);
        }
        scheduledConflict(ids.getFirst(),List.of(ids.get(1)));
        scheduledConflict(ids.getFirst(),ids.subList(2,4));
    }

    private void scheduledConflict(String subject,List<String> peers) throws Exception {
        UUID registry=UUID.fromString(subject);
        var disabledDocs=new HashSet<UUID>();
        for (String id:peers) disabledDocs.add(UUID.fromString(managed(id).get("documentId").asString()));
        var priorEvidence=evidence.read(search.search("접수 내역",100)).stream()
                .filter(e -> disabledDocs.contains(e.source().documentId())).toList();
        check(priorEvidence.stream().map(e -> e.source().documentId()).distinct().count()==peers.size(),
                "all peers retrieved before deactivation");
        var oldIndex=index();
        int fetches=fetched.get();
        int oldVersion=managed(subject).get("version").asInt();
        revision.incrementAndGet();
        db.update("update managed_official_document set last_attempt_day=current_date-7 where registry_id=?",registry);
        db.execute("create sequence fixture_build_number");
        db.execute("""
                create function fixture_build_gate() returns trigger language plpgsql as $$
                begin perform pg_advisory_xact_lock(73081,nextval('fixture_build_number')::integer); return new; end $$
                """);
        db.execute("create trigger fixture_build_gate after insert on document_search_build for each row execute function fixture_build_gate()");
        try (var workers=java.util.concurrent.Executors.newSingleThreadExecutor(); var gate=db.getDataSource().getConnection();
             var sql=gate.createStatement()) {
            try {
                for (int i=1;i<=peers.size();i++) sql.executeQuery("select pg_advisory_lock(73081,"+i+")").close();
                var refresh=workers.submit(management::checkDaily);
                for (int i=0;i<peers.size();i++) {
                    int attempt=i+1;
                    IndexTransactionProbe.await(() -> refresh.isDone() || db.queryForObject("""
                            select exists(select from pg_locks where locktype='advisory' and not granted
                            and classid=73081 and objid=? and objsubid=2 and database=(select oid from pg_database where datname=current_database()))
                            """,Boolean.class,attempt));
                    check(!refresh.isDone(),"scheduled build reached expected attempt "+attempt);
                    String peer=peers.get(i);
                    call(PATH+"/"+peer+"/disable",Map.of("revision",managed(peer).get("revision").asLong()),204);
                    sql.executeQuery("select pg_advisory_unlock(73081,"+attempt+")").close();
                }
                refresh.get(180,java.util.concurrent.TimeUnit.SECONDS);
            } finally { sql.executeQuery("select pg_advisory_unlock_all()").close(); }
            check(db.queryForObject("select last_value from fixture_build_number",Integer.class)==2,"exactly two build attempts");
        } finally {
            db.execute("drop trigger fixture_build_gate on document_search_build");
            db.execute("drop function fixture_build_gate()");
            db.execute("drop sequence fixture_build_number");
        }
        boolean successful=peers.size()==1;
        var result=managed(subject);
        check(fetched.get()==fetches+1 && result.get("version").asInt()==oldVersion+1,"one fetch and one new revision");
        check(result.get("searchable").asBoolean()==successful && oldIndex.equals(index())!=successful,"publication and pointer match outcome");
        if (!successful) check("DOCUMENT_STATE_CHANGED".equals(result.get("error").asString()),"state conflict reported for manual retry");
        check(db.queryForObject("select refresh_failures from managed_official_document where registry_id=?",Integer.class,registry)
                ==(successful?0:1),"one job failure at most");
        var hits=search.search("접수 내역",100);
        check(hits.passages().stream().noneMatch(p -> disabledDocs.contains(p.documentId()))
                && !evidence.current(priorEvidence.stream().map(evidence::reference).toList()),"disabled peers excluded from retrieval and guidance");
        UUID current=UUID.fromString(result.get("documentId").asString());
        check(hits.passages().stream().anyMatch(p -> p.documentId().equals(current))==successful,"current revision visibility");
        if (successful) {
            check(db.queryForObject("""
                    select count(*) from document_search_member m join document_search_pointer p on p.active_id=m.index_id
                    join source_chunk c on c.id=m.chunk_id where c.source_document_id=any(?::uuid[])
                    """,Integer.class,(Object)disabledDocs.toArray(UUID[]::new))==0,"replacement physically excludes disabled peers");
        }
        System.out.println("VERIFIED scheduled refresh: one fetch, two build attempts, new revision published="+successful);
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
