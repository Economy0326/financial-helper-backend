package com.financialhelper.source;

import com.financialhelper.account.AccountProvider;
import com.financialhelper.account.AccountSessionCookie;
import com.financialhelper.account.AccountSessionService;
import com.financialhelper.retrieval.KureRuntimeClient;
import com.financialhelper.retrieval.RetrievalCorpusSnapshotService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
@AutoConfigureMockMvc(print = org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint.NONE)
@ActiveProfiles("test")
class DocumentClaimBatchReadyIntegrationTest {
    private static final int browserPort = DocumentEvidenceBrowser.freePort();
    @org.springframework.test.context.DynamicPropertySource
    static void browserProperties(org.springframework.test.context.DynamicPropertyRegistry props) {
        if ("true".equals(System.getenv("FH_DOCUMENT_BROWSER"))) {
            props.add("app.cors.allowed-origin", () -> "http://localhost:" + browserPort);
        }
    }
    @org.springframework.boot.test.web.server.LocalServerPort int httpPort;
    @Autowired org.springframework.security.web.FilterChainProxy securityFilters;
    @Autowired org.springframework.security.web.csrf.CookieCsrfTokenRepository csrfRepository;
    @Autowired JdbcTemplate jdbc;
    @Autowired SourceRegistryRepository registries;
    @Autowired SourceDocumentRepository documents;
    @Autowired SourceDocumentWriter writer;
    @Autowired AccountSessionService sessions;
    @Autowired ActiveRetrievalGenerationPersistenceService active;
    @Autowired RetrievalCorpusSnapshotService corpus;
    @Autowired DocumentClaimReviewerService reviewer;
    @Autowired com.financialhelper.retrieval.KureRuntimeProperties kureProperties;
    @Autowired com.financialhelper.retrieval.SourceKeywordSearchService keyword;
    @Autowired SourceChunkPersistenceService chunkPersistence;
    @Autowired MockMvc mvc;
    @MockitoBean com.financialhelper.retrieval.KureRuntimeHttpClient kure;
    @MockitoBean com.financialhelper.retrieval.KureRuntimeCompatibility compatibility;
    @Autowired DocumentChangeService changes;
    @MockitoBean OfficialSourceVerificationService verifier;

    private final ConcurrentHashMap<UUID, Integer> counts = new ConcurrentHashMap<>();
    private com.financialhelper.retrieval.KureRuntimeHttpClient configureKure(boolean real) {
        var realClient = real ? new com.financialhelper.retrieval.KureRuntimeHttpClient(kureProperties,
                tools.jackson.databind.json.JsonMapper.builder().build()) : null;
        if (real) {
            when(kure.metadata()).thenAnswer(call -> realClient.metadata());
            when(kure.query(any())).thenAnswer(call -> realClient.query(call.getArgument(0)));
            doAnswer(call -> { new com.financialhelper.retrieval.KureRuntimeCompatibility(tools.jackson.databind.json.JsonMapper.builder().build())
                    .requireCompatible(call.getArgument(0), call.getArgument(1)); return null; }).when(compatibility).requireCompatible(any(), any());
        } else {
            when(kure.query(any())).thenAnswer(call -> {
                KureRuntimeClient.KureRuntimeQueryRequest request = call.getArgument(0);
                var hits = request.allowedDocumentIds().stream().map(id -> new KureRuntimeClient.KureRuntimeQueryResult.Hit(id, 1, 1.0, request.generationId())).toList();
                return new KureRuntimeClient.KureRuntimeQueryResult(request.generationId(), hits);
            });
        }
        when(kure.build(any())).thenAnswer(call -> {
            KureRuntimeClient.KureRuntimeBuildRequest request = call.getArgument(0);
            assertThat(request.documents()).allMatch(document -> document.text().startsWith("합성 테스트 "));
            assertThat(request.documents()).noneMatch(document -> document.text().contains("검토전용문맥표식"));
            assertThat(request.documents()).noneMatch(document -> document.text().endsWith("\n공식 채널"));
            counts.put(request.generationId(), request.documents().size());
            if (real) return realClient.build(request);
            return new KureRuntimeClient.KureRuntimeBuildResult(request.generationId(), request.documents().stream().map(KureRuntimeClient.KureRuntimeBuildRequest.Document::id).toList(), "{}");
        });
        when(kure.readiness(any())).thenAnswer(call -> {
            UUID id = call.getArgument(0);
            String hash = jdbc.queryForObject("SELECT corpus_snapshot_sha256 FROM retrieval_generation WHERE id=?", String.class, id);
            return real ? realClient.readiness(id) : new KureRuntimeClient.KureRuntimeReadiness(id, true, counts.get(id), "{\"corpusSnapshotSha256\":\"" + hash + "\"}");
        });
        return realClient;
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "FH_DOCUMENT_BROWSER", matches = "true")
    void currentDocumentBrowser() throws Exception {
        configureKure(false);
        var editor = sessions.createSession(AccountProvider.NAVER, "editor-" + UUID.randomUUID(), "fixture");
        var cookie = new Cookie(AccountSessionCookie.NAME, editor.rawToken());
        jdbc.update("INSERT INTO source_reviewer_grant(account_id,granted_by) VALUES (?,'isolated')", editor.account().getId());
        assertThat(active.currentId()).isEmpty();
        var other = sessions.createSession(AccountProvider.NAVER, "other-" + UUID.randomUUID(), "fixture");
        var loan = createClaim(cookie, "합성 대출 신청은 공식 채널에서 확인해야 합니다.", true);
        var deposit = createClaim(cookie, "합성 예금 신청은 대상인 경우 지정된 금융기관에서 확인해야 하며, 다만 만료된 계약은 제외합니다.");
        UUID comparisonId = comparisonDocument(cookie, true, "", "", other.account().getId());
        UUID generation = prepare(cookie, loan.document(), deposit.document());
        run(cookie, generation, "build", 204);
        run(cookie, generation, "activate", 204);
        assertThat(reviewer.evaluateEligibility(loan.document(), loan.candidate(), loan.hash(), "EXTERNAL_AI").eligible()).isTrue();
        var faq = java.util.Map.of("claimId", loan.candidate(), "question", "합성 대출 신청 안내", "displayOrder", 1,
                "published", true, "meaningConfirmed", true);
        mvc.perform(post("/api/v1/source-review/faq").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(faq))).andExpect(status().isOk());
        var user = sessions.createSession(AccountProvider.NAVER, "user-" + UUID.randomUUID(), "fixture");
        UUID inheritedDocument = comparisonDocument(cookie, false, "", "");
        restoreBrowserCsrf();
        DocumentEvidenceBrowser.run(httpPort, browserPort, user.rawToken(), other.rawToken(), editor.rawToken(), comparisonId, inheritedDocument, () -> {
            mvc.perform(post("/api/v1/source-review/document-claims/" + loan.document() + "/" + loan.candidate() + "/withdraw")
                    .cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"expectedRawSha256\":\"" + loan.hash() + "\",\"reason\":\"synthetic\"}")).andExpect(status().isNoContent());
            restoreBrowserCsrf();
        }, () -> {
            UUID replacement = prepare(cookie, comparisonId);
            run(cookie, replacement, "build", 204);
            run(cookie, replacement, "activate", 204);
            restoreBrowserCsrf();
        }, () -> {
            UUID third = thirdVersion(cookie, comparisonId);
            UUID saved = jdbc.queryForObject("SELECT report_id FROM report_change_read GROUP BY report_id", UUID.class);
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/information-evidence-snapshots/reports/"+saved+"/changes")
                    .cookie(new Cookie(AccountSessionCookie.NAME, other.rawToken())))
                    .andExpect(status().isOk())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.length()").value(1))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[0].comparison").doesNotExist());
            var onward = changeRequest(third,"%갱신 대상%","%연장 대상%");
            postChange(cookie,"/api/v1/source-review/document-claims/"+third+"/change-decisions",onward,200);
            UUID ready = prepare(cookie,third);
            run(cookie,ready,"build",204);
            run(cookie,ready,"activate",204);
            restoreBrowserCsrf();
            sessions.revoke(editor.rawToken());
        });
    }

    private UUID comparisonDocument(Cookie cookie, boolean publicScope, String oldExtra, String newExtra) throws Exception {
        return comparisonDocument(cookie, publicScope, oldExtra, newExtra, null);
    }

    private UUID comparisonDocument(Cookie cookie, boolean publicScope, String oldExtra, String newExtra, UUID reportOwner) throws Exception {
        UUID registry = UUID.randomUUID();
        String url = "https://synthetic.invalid/" + registry;
        jdbc.update("INSERT INTO source_registry(id,source_key,organization_name,official_domain,canonical_url,acquisition_type,content_selector) VALUES (?,?,'Synthetic','synthetic.invalid',?,'HTML','.body')",
                registry, "compare-" + registry, url);
        String prefix = "<div class='body'><h2>신청 안내</h2><p>합성 대출은 공식 채널에서 신청할 수 있습니다.</p><h2>적용 안내</h2><p>";
        UUID id = null;
        for (String statement : java.util.List.of("대출 신청 대상인 경우 지정된 금융기관에서 확인해야 하며, 다만 일부 상품은 제외합니다.", "대출 갱신 대상인 경우 지정된 금융기관에서 확인해야 하며, 다만 일부 계약은 제외합니다.")) {
            UUID next = registerComparisonVersion(cookie,registry,url,id == null ? 1 : 2,
                    prefix + statement + "</p>" + (id == null ? oldExtra : newExtra) + "</div>",publicScope);
            if (id == null && reportOwner != null) seedHistoricalReport(cookie, next, reportOwner, oldExtra.isEmpty() ? 1 : 2);
            id = next;
        }
        return id;
    }

    private UUID registerComparisonVersion(Cookie cookie, UUID registry, String url, int version, String html, boolean publicScope) throws Exception {
        var json = tools.jackson.databind.json.JsonMapper.builder().build();
        String root = "/api/v1/source-review/document-claims";
        var payload = java.util.Map.of("registryId", registry, "basisUrl", url, "title", "합성 테스트 판본 비교 안내",
                "html", html, "reason", "합성 자료 비교", "privacyReviewed", true,
                "thirdPartyReviewed", true, "storageApproved", true);
        var result = mvc.perform(post(root + "/text-registration").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(payload))).andExpect(status().isOk()).andReturn().getResponse();
        var doc = json.readTree(result.getContentAsString(StandardCharsets.UTF_8));
        UUID next = UUID.fromString(doc.get("documentId").asString());
        String hash = doc.get("storedTextSha256").asString();
        if (publicScope) {
            var previousUsage = jdbc.queryForObject("SELECT id FROM source_document_usage_review WHERE source_document_id=?", UUID.class, next);
            var usage = java.util.Map.of("expectedRawSha256",hash,"documentVersion",version,"basisUrl",url,
                    "scopes",java.util.List.of("STORE","EXTRACT","REVIEW","SEARCH","EXCERPT"),"privacyReviewed",true,
                    "thirdPartyReviewed",true,"decision","ALLOWED","reason","합성 자료 비교","expectedPreviousReviewId",previousUsage);
            mvc.perform(post(root+"/"+next+"/usage-review").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(usage))).andExpect(status().isOk());
        }
        for (String candidate : jdbc.queryForList("""
                SELECT c.candidate_id FROM source_document_claim c JOIN source_applicability_review r ON r.id=c.review_id
                WHERE c.source_document_id=? AND r.review_status='PENDING'
                """,String.class,next)) {
            mvc.perform(post(root + "/" + next + "/" + candidate + "/decision").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(java.util.Map.of("expectedRawSha256", hash, "decision", "APPROVE"))))
                    .andExpect(status().isNoContent());
        }
        return next;
    }

    private UUID thirdVersion(Cookie cookie, UUID second) throws Exception {
        var before = documents.findWithSourceRegistryById(second).orElseThrow();
        return registerComparisonVersion(cookie,before.getSourceRegistry().getId(),before.getCanonicalUrl(),3,
                "<div class='body'><h2>신청 안내</h2><p>합성 대출은 공식 채널에서 신청할 수 있습니다.</p><h2>적용 안내</h2>"
                + "<p>대출 연장 대상인 경우 전담 금융기관에서 확인해야 하며, 다만 만료된 계약은 제외합니다.</p></div>",true);
    }

    // A synthetic saved item from the actual v1 generation, before registration of the superseding version.
    private void seedHistoricalReport(Cookie reviewerCookie, UUID document, UUID owner, int expectedItems) throws Exception {
        UUID generation = prepare(reviewerCookie, document);
        run(reviewerCookie, generation, "build", 204);
        run(reviewerCookie, generation, "activate", 204);
        UUID snapshot = UUID.randomUUID();
        jdbc.update("INSERT INTO document_claim_snapshot(id,account_id,retrieval_generation_id,question) VALUES (?,?,?,?)",
                snapshot, owner, generation, "합성 변경 검토 기록");
        assertThat(jdbc.update("""
                INSERT INTO document_claim_snapshot_item(snapshot_id,candidate_id,review_id,source_chunk_id,source_document_id,
                        document_version,raw_sha256,content_sha256,position)
                SELECT ?,c.candidate_id,c.review_id,c.source_chunk_id,c.source_document_id,c.document_version,c.raw_sha256,c.content_sha256,row_number() OVER (ORDER BY c.candidate_id)-1
                FROM source_document_claim c JOIN source_chunk sc ON sc.id=c.source_chunk_id
                JOIN retrieval_generation_claim_review g ON g.review_id=c.review_id AND g.source_chunk_id=sc.id AND g.retrieval_generation_id=?
                WHERE c.source_document_id=? AND (sc.body LIKE '%일부 상품%' OR sc.body LIKE '%지정 창구%')
                """, snapshot, generation, document)).isEqualTo(expectedItems);
        jdbc.update("INSERT INTO document_claim_report(id,account_id,snapshot_id) VALUES (?,?,?)", UUID.randomUUID(), owner, snapshot);
    }

    private void restoreBrowserCsrf() {
        // MockMvc csrf() swaps this filter's token repository during fixture setup.
        var filter = securityFilters.getFilters("/api/v1/information-evidence-snapshots").stream()
                .filter(org.springframework.security.web.csrf.CsrfFilter.class::isInstance).findFirst().orElseThrow();
        org.springframework.test.util.ReflectionTestUtils.setField(filter, "tokenRepository", csrfRepository);
    }

    @Test void firstBatchThenReapprovalRequiresANewGeneration() throws Exception {
        boolean real = "true".equals(System.getenv("FH_R4B2_REAL_KURE"));
        var realClient = configureKure(real);
        var login = sessions.createSession(AccountProvider.NAVER, "batch-" + UUID.randomUUID(), "fixture");
        Cookie cookie = new Cookie(AccountSessionCookie.NAME, login.rawToken());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options("/api/v1/information-evidence-snapshots/reports/" + UUID.randomUUID())
                        .header("Origin", "http://localhost:3000")
                        .header("Access-Control-Request-Method", "DELETE")
                        .header("Access-Control-Request-Headers", "x-xsrf-token"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Access-Control-Allow-Methods", org.hamcrest.Matchers.containsString("DELETE")));
        jdbc.update("INSERT INTO source_reviewer_grant(account_id,granted_by) VALUES (?,'isolated')", login.account().getId());
        assertThat(active.currentId()).isEmpty();
        var first = createClaim(cookie, "합성 대출 신청은 공식 채널에서 확인해야 합니다.\n검토전용문맥표식입니다.");
        var second = createClaim(cookie, "합성 예금 신청은 지정된 금융기관에서 확인해야 합니다.");
        String selection = "{\"documentIds\":[\"" + first.document() + "\"]}";
        mvc.perform(post("/api/v1/source-review/document-claims/batch-ready").cookie(cookie).contentType(MediaType.APPLICATION_JSON).content(selection)).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/source-review/document-claims/batch-ready").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(selection)).andExpect(status().isForbidden());
        long firstStart = System.nanoTime();
        UUID generation = prepare(cookie, first.document(), second.document());
        run(cookie, generation, "build", 204); run(cookie, generation, "activate", 204);
        System.out.println("READY_FIRST_MS=" + java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - firstStart));
        long generationCount = jdbc.queryForObject("SELECT count(*) FROM retrieval_generation", Long.class);
        String unchangedBody = "{\"documentIds\":[\"" + first.document() + "\",\"" + second.document() + "\"]}";
        mvc.perform(post("/api/v1/source-review/document-claims/batch-ready/unchanged").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(unchangedBody))
                .andExpect(status().isForbidden());
        long repeatStart = System.nanoTime();
        mvc.perform(post("/api/v1/source-review/document-claims/batch-ready/unchanged").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(unchangedBody))
                .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string("true"));
        System.out.println("READY_UNCHANGED_MS=" + java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - repeatStart));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM retrieval_generation", Long.class)).isEqualTo(generationCount);
        assertThat(active.currentId()).contains(generation);
        if (real) {
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/ready"))
                    .andExpect(status().isOk())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.dependencies.openai").value("DISABLED"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.dependencies.kure").value("READY"));
        }
        assertThat(counts).hasSize(1);
        UUID reused = prepare(cookie, first.document(), second.document());
        assertThat(reused).isEqualTo(generation);
        run(cookie, reused, "build", 204); run(cookie, reused, "activate", 204);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM retrieval_generation", Long.class)).isEqualTo(generationCount);
        assertThat(counts).hasSize(1);
        var json = tools.jackson.databind.json.JsonMapper.builder().build();
        String faqBody = json.writeValueAsString(java.util.Map.of("claimId",first.candidate(),"claimIds",java.util.List.of(first.candidate(),second.candidate()),"question","합성 금융정보 신청 방법은?","displayOrder",1,"published",true,"meaningConfirmed",true));
        mvc.perform(post("/api/v1/source-review/faq").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(faqBody)).andExpect(status().isForbidden());
        String faqResponse = mvc.perform(post("/api/v1/source-review/faq").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(faqBody))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String faqId = json.readTree(faqResponse).get("id").asString();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/faq"))
                .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[0].evidence[0].claimId").value(first.candidate())).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[0].evidence.length()").value(2));
        String unpublished = json.writeValueAsString(java.util.Map.of("claimId",first.candidate(),"question","합성 질문 수정","displayOrder",2,"published",false,"meaningConfirmed",true));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/v1/source-review/faq/"+faqId).cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(unpublished)).andExpect(status().isOk());
        String defaultOrder = json.writeValueAsString(java.util.Map.of("claimId", second.candidate(), "question", "합성 새 질문", "published", false, "meaningConfirmed", true));
        String defaultFaq = mvc.perform(post("/api/v1/source-review/faq").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(defaultOrder))
                .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.displayOrder").value(3))
                .andReturn().getResponse().getContentAsString();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/v1/source-review/faq/" + json.readTree(defaultFaq).get("id").asString()).cookie(cookie).with(csrf()))
                .andExpect(status().isNoContent());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/faq")).andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$").isEmpty());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/v1/source-review/faq/"+faqId).cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(faqBody)).andExpect(status().isOk());
        String reportQuestion = "대출과 예금 차이는 무엇인가요?";
        String reportBody = json.writeValueAsString(java.util.Map.of("question",reportQuestion));
        String snapJson = mvc.perform(post("/api/v1/information-evidence-snapshots").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(reportBody))
                .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.evidence.length()").value(2)).andReturn().getResponse().getContentAsString();
        String multiSnapshot = json.readTree(snapJson).get("snapshotId").asString();
        UUID snapshotId = UUID.fromString(multiSnapshot);
        assertThat(jdbc.queryForObject("SELECT question FROM document_claim_snapshot WHERE id=?", String.class, snapshotId))
                .startsWith("sha256:").doesNotContain(reportQuestion);
        String wrongQuestion = json.writeValueAsString(java.util.Map.of("question", "다른 합성 질문"));
        mvc.perform(post("/api/v1/information-evidence-snapshots/"+multiSnapshot+"/report").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(wrongQuestion)).andExpect(status().isConflict());
        String savedJson = mvc.perform(post("/api/v1/information-evidence-snapshots/"+multiSnapshot+"/report").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(reportBody)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(jdbc.queryForObject("SELECT question FROM document_claim_snapshot WHERE id=?", String.class, snapshotId)).isEqualTo(reportQuestion);
        String multiReport = json.readTree(savedJson).get("reportId").asString();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/source-review/document-claims/"+first.document()+"/change-status")).andExpect(status().isForbidden());
        String currentHash = jdbc.queryForObject("SELECT content_sha256 FROM source_document WHERE id=?", String.class, first.document());
        var unchanged = new OfficialSourceVerificationService.Result(first.document(), 1, first.hash(), "official", "official", OffsetDateTime.now(), 200, true, first.hash(), currentHash, "test", "HTML_NORMALIZED_MATCH_RAW_CHANGED_REVIEW_REQUIRED", false, true, false);
        var changed = new OfficialSourceVerificationService.Result(first.document(), 1, first.hash(), "official", "official", OffsetDateTime.now().plusSeconds(1), 200, true, "other", "different", "test", "CONTENT_CHANGED_REVIEW_REQUIRED", false, true, false);
        when(verifier.verifyRegistered(anyString(), eq(first.document()), anyBoolean())).thenReturn(unchanged).thenThrow(new IllegalStateException("synthetic unavailable")).thenReturn(changed)
                .thenThrow(new IllegalStateException("synthetic unavailable")).thenReturn(
                        new OfficialSourceVerificationService.Result(first.document(), 1, first.hash(), "official", "redirect",
                                OffsetDateTime.now(), 200, true, first.hash(), currentHash, "test", "FINAL_URL_CHANGED_REVIEW_REQUIRED", false, true, false))
                .thenReturn(unchanged);
        String checkUrl = "/api/v1/source-review/document-claims/"+first.document()+"/change-check";
        mvc.perform(post(checkUrl).cookie(cookie).with(csrf())).andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.result").value("UNCHANGED"));
        mvc.perform(post(checkUrl).cookie(cookie).with(csrf())).andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.result").value("FAILED")).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.changeDetected").value(false));
        var lastSuccess = jdbc.queryForObject("SELECT last_success_at FROM document_change_observation WHERE source_document_id=?", OffsetDateTime.class, first.document());
        assertThat(lastSuccess).isNotNull();
        changes.checkRegisteredDocuments();
        assertThat(jdbc.queryForObject("SELECT last_result FROM document_change_observation WHERE source_document_id=?", String.class, first.document())).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT last_success_at FROM document_change_observation WHERE source_document_id=?", OffsetDateTime.class, first.document())).isEqualTo(lastSuccess);
        jdbc.update("UPDATE document_change_observation SET checked_at=CURRENT_TIMESTAMP-interval '2 hours' WHERE source_document_id=?", first.document());
        // A surviving lease belongs to another worker. Expiry simulates a worker that stopped mid-check.
        jdbc.update("UPDATE document_change_observation SET attempt_id=?,lease_until=CURRENT_TIMESTAMP+interval '5 minutes' WHERE source_document_id=?", UUID.randomUUID(), first.document());
        changes.checkRegisteredDocuments();
        mvc.perform(post(checkUrl).cookie(cookie).with(csrf())).andExpect(status().isConflict());
        jdbc.update("UPDATE document_change_observation SET lease_until=CURRENT_TIMESTAMP-interval '1 minute' WHERE source_document_id=?", first.document());
        changes.checkRegisteredDocuments();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/source-review/document-claims/"+first.document()+"/change-status").cookie(cookie))
                .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.result").value("CHANGED"));
        for (String next : java.util.List.of("FAILED", "INCOMPARABLE", "UNCHANGED")) {
            mvc.perform(post(checkUrl).cookie(cookie).with(csrf())).andExpect(status().isOk())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.result").value(next))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.changeDetected").value(true))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.lastSuccessAt").isString());
        }
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/source-review/document-claims/"+first.document()+"/change-status").cookie(cookie)).andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.changeDetected").value(true));
        assertThat(reviewer.evaluateEligibility(first.document(), first.candidate(), first.hash(), "EXTERNAL_AI").eligible()).isFalse();
        assertThat(corpus.readyChunks(generation).stream().anyMatch(c -> c.sourceChunkId().equals(first.chunk()))).isFalse();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/faq")).andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$").isEmpty());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/information-evidence-snapshots/reports/"+multiReport).cookie(cookie)).andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.status").value("PARTIAL"));
        mvc.perform(post("/api/v1/source-review/faq/"+faqId+"/unpublish").with(csrf())).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/source-review/faq/"+faqId+"/unpublish").cookie(cookie).with(csrf())).andExpect(status().isNoContent());
        jdbc.update("DELETE FROM document_change_observation WHERE source_document_id=?", first.document());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/v1/source-review/faq/"+faqId).cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(faqBody)).andExpect(status().isOk());
        var other = sessions.createSession(AccountProvider.NAVER, "faq-other-"+UUID.randomUUID(), "fixture");
        Cookie otherCookie = new Cookie(AccountSessionCookie.NAME, other.rawToken());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/information-evidence-snapshots/reports/"+multiReport).cookie(otherCookie)).andExpect(status().isNotFound());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/v1/information-evidence-snapshots/reports/"+multiReport).cookie(otherCookie).with(csrf())).andExpect(status().isNotFound());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/information-evidence-snapshots/reports").cookie(cookie)).andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[0].reportId").value(multiReport));
        var clarificationJson = mvc.perform(post("/api/v1/information-evidence-snapshots").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"합성\"}"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.status").value("NEEDS_CLARIFICATION"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.evidence").isEmpty())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.options[0].label").isNotEmpty())
                .andReturn().getResponse().getContentAsString();
        var clarificationMapper = tools.jackson.databind.json.JsonMapper.builder().build();
        var selected = clarificationMapper.readTree(clarificationJson).get("options").get(0);
        String selectedBody = clarificationMapper.writeValueAsString(java.util.Map.of("question", "합성", "selection",
                java.util.Map.of("title", selected.get("title").asString())));
        mvc.perform(post("/api/v1/information-evidence-snapshots").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(selectedBody))
                .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.status").value("READY_CANDIDATES"));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/information-evidence-snapshots/topics"))
                .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[0]").isNotEmpty());
        mvc.perform(post("/api/v1/information-evidence-snapshots").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"대출과 예금 차이는 무엇인가요?\"}"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.status").value("READY_CANDIDATES"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.evidence.length()").value(2));
        mvc.perform(post("/api/v1/information-evidence-snapshots/" + UUID.randomUUID() + "/explanation")
                        .cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}")).andExpect(status().isForbidden());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/information-evidence-snapshots/explanation-quota")
                        .cookie(cookie)).andExpect(status().isForbidden());
        assertThat(active.currentId()).contains(generation);
        assertThat(corpus.readyChunks(generation)).extracting(RetrievalCorpusSnapshotService.EligibleChunk::sourceChunkId).contains(first.chunk(), second.chunk());
        assertThat(keyword.searchApproved("대출", 10)).extracting(SourceChunk::getId).contains(first.chunk());
        long beforeGuest = jdbc.queryForObject("SELECT count(*) FROM document_claim_snapshot", Long.class);
        String guestBody = "{\"question\":\"합성 대출 신청\"}";
        mvc.perform(post("/api/v1/information-evidence-snapshots").contentType(MediaType.APPLICATION_JSON).content(guestBody))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/information-evidence-snapshots").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(guestBody))
                .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.status").value("READY_CANDIDATES"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.snapshotId").doesNotExist())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.evidence[0].claimId").value(first.candidate()));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM document_claim_snapshot", Long.class)).isEqualTo(beforeGuest);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/information-evidence-snapshots/" + UUID.randomUUID()))
                .andExpect(status().isForbidden());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/information-evidence-snapshots/reports/" + UUID.randomUUID()))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/information-evidence-snapshots/" + UUID.randomUUID() + "/explanation").with(csrf()))
                .andExpect(status().isForbidden());
        if (real) assertThat(realClient.query(new KureRuntimeClient.KureRuntimeQueryRequest(generation, "대출 신청", 2,
                java.util.Set.of(first.chunk(), second.chunk()))).results()).isNotEmpty();
        UUID snapshot = null;
        UUID report = null;
        if (real) {
            String question = "합성 대출 신청은 공식 채널에서 확인해야 합니다";
            var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
            String body = mapper.writeValueAsString(java.util.Map.of("question", question));
            String result = mvc.perform(post("/api/v1/information-evidence-snapshots").cookie(cookie).with(csrf())
                    .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            var evidence = mapper.readTree(result);
            assertThat(evidence.get("status").asString()).isEqualTo("READY_CANDIDATES");
            snapshot = UUID.fromString(evidence.get("snapshotId").asString());
            String reportJson = mvc.perform(post("/api/v1/information-evidence-snapshots/" + snapshot + "/report").cookie(cookie).with(csrf())
                    .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            report = UUID.fromString(mapper.readTree(reportJson).get("reportId").asString());
        }
        String path = "/api/v1/source-review/document-claims/" + first.document() + "/" + first.candidate();
        mvc.perform(post(path + "/withdraw").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedRawSha256\":\"" + first.hash() + "\",\"reason\":\"test\"}")).andExpect(status().isNoContent());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/faq")).andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$").isEmpty());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/information-evidence-snapshots/reports/"+multiReport).cookie(cookie)).andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.status").value("PARTIAL"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.evidence[0].claimId").value(second.candidate()));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/v1/information-evidence-snapshots/reports/"+multiReport).cookie(cookie).with(csrf())).andExpect(status().isNoContent());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/v1/source-review/faq/"+faqId).cookie(cookie).with(csrf())).andExpect(status().isNoContent());
        assertThat(corpus.readyChunks(generation)).extracting(RetrievalCorpusSnapshotService.EligibleChunk::sourceChunkId).doesNotContain(first.chunk()).contains(second.chunk());
        mvc.perform(post("/api/v1/source-review/document-claims/batch-ready/unchanged").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(unchangedBody))
                .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string("false"));
        mvc.perform(post("/api/v1/information-evidence-snapshots").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(guestBody))
                .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.status").value("NO_MATCH"));
        if (real) {
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/information-evidence-snapshots/" + snapshot).cookie(cookie))
                    .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.status").value("STALE"));
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/information-evidence-snapshots/reports/" + report).cookie(cookie))
                    .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.status").value("STALE"));
            mvc.perform(post("/api/v1/information-evidence-snapshots").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"question\":\"합성 대출 신청은 공식 채널에서 확인해야 합니다\"}"))
                    .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.status").value("NO_MATCH"));
        }
        UUID removal = prepare(cookie, first.document());
        run(cookie, removal, "build", 204); run(cookie, removal, "activate", 204);
        assertThat(active.currentId()).contains(removal);
        assertThat(corpus.readyChunks(removal)).extracting(RetrievalCorpusSnapshotService.EligibleChunk::sourceChunkId)
                .doesNotContain(first.chunk()).contains(second.chunk());
        mvc.perform(post(path + "/decision").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedRawSha256\":\"" + first.hash() + "\",\"decision\":\"APPROVE\"}")).andExpect(status().isNoContent());
        assertThat(corpus.readyChunks(generation)).extracting(RetrievalCorpusSnapshotService.EligibleChunk::sourceChunkId).doesNotContain(first.chunk());
        mvc.perform(post("/api/v1/source-review/document-claims/batch-ready/unchanged").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(unchangedBody))
                .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string("false"));
        UUID replacement = prepare(cookie, first.document());
        run(cookie, replacement, "build", 204); run(cookie, replacement, "activate", 204);
        assertThat(active.currentId()).contains(replacement);
        assertThat(corpus.readyChunks(replacement)).extracting(RetrievalCorpusSnapshotService.EligibleChunk::sourceChunkId).contains(first.chunk(), second.chunk());
        if (real) {
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/information-evidence-snapshots/" + snapshot).cookie(cookie))
                    .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.status").value("STALE"));
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/information-evidence-snapshots/reports/" + report).cookie(cookie))
                    .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.status").value("STALE"));
            mvc.perform(post("/api/v1/information-evidence-snapshots").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"question\":\"합성 대출 신청은 공식 채널에서 확인해야 합니다\"}"))
                    .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.status").value("READY_CANDIDATES"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.evidence[0].claimId").value(first.candidate()));
        }
        // Coexisting extraction versions require an explicit selection and replace only this document.
        String versionFaq = mvc.perform(post("/api/v1/source-review/faq").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(faqBody))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String versionFaqId = json.readTree(versionFaq).get("id").asString();
        UUID legacyChunk = addLegacyClaim(cookie, first);
        mvc.perform(post("/api/v1/source-review/document-claims/batch-ready").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"documentIds\":[\"" + first.document() + "\"]}")).andExpect(status().isConflict());
        assertThat(active.currentId()).contains(replacement);
        UUID legacyGeneration = prepareVersion(cookie, first.document(), "LEGACY");
        run(cookie, legacyGeneration, "build", 204); run(cookie, legacyGeneration, "activate", 204);
        assertThat(corpus.readyChunks(legacyGeneration)).extracting(RetrievalCorpusSnapshotService.EligibleChunk::sourceChunkId)
                .contains(legacyChunk, second.chunk()).doesNotContain(first.chunk());
        String legacyCandidate = jdbc.queryForObject("SELECT candidate_id FROM source_document_claim WHERE source_chunk_id=?", String.class, legacyChunk);
        String eligiblePath = "/api/v1/source-review/faq/eligible-claims?documentId=" + first.document();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(eligiblePath))
                .andExpect(status().isForbidden());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(eligiblePath).cookie(cookie))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$", org.hamcrest.Matchers.hasItem(legacyCandidate)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$", org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasItem(first.candidate()))));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/faq")).andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$").isEmpty());
        replacement = prepareVersion(cookie, first.document(), "LATEST");
        run(cookie, replacement, "build", 204); run(cookie, replacement, "activate", 204);
        assertThat(corpus.readyChunks(replacement)).extracting(RetrievalCorpusSnapshotService.EligibleChunk::sourceChunkId)
                .contains(first.chunk(), second.chunk()).doesNotContain(legacyChunk);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(eligiblePath).cookie(cookie))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$", org.hamcrest.Matchers.hasItem(first.candidate())))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$", org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasItem(legacyCandidate))));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/faq")).andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[0].evidence[0].claimId").value(first.candidate()));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/v1/source-review/faq/" + versionFaqId).cookie(cookie).with(csrf())).andExpect(status().isNoContent());
        UUID failing = prepareVersion(cookie, first.document(), "LEGACY");
        doThrow(new com.financialhelper.retrieval.KureRuntimeException("synthetic build failure")).when(kure).build(any());
        mvc.perform(post("/api/v1/source-review/document-claims/batch-ready/" + failing + "/build").cookie(cookie).with(csrf()))
                .andExpect(status().is5xxServerError());
        assertThat(active.currentId()).contains(replacement);
        String rightsFaq = mvc.perform(post("/api/v1/source-review/faq").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(faqBody))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String rightsFaqId = json.readTree(rightsFaq).get("id").asString();
        UUID usageId = jdbc.queryForObject("SELECT id FROM source_document_usage_review WHERE source_document_id=? ORDER BY decided_at DESC LIMIT 1", UUID.class, first.document());
        String sourceUrl = jdbc.queryForObject("SELECT canonical_url FROM source_document WHERE id=?", String.class, first.document());
        String hold = json.writeValueAsString(java.util.Map.of("expectedRawSha256",first.hash(),"documentVersion",1,"basisUrl",sourceUrl,"scopes",java.util.List.of(),"privacyReviewed",false,"thirdPartyReviewed",false,"decision","HOLD","reason","isolated test","expectedPreviousReviewId",usageId.toString()));
        mvc.perform(post("/api/v1/source-review/document-claims/"+first.document()+"/usage-review").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(hold)).andExpect(status().isOk());
        mvc.perform(post("/api/v1/source-review/document-claims/batch-ready/unchanged").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(unchangedBody))
                .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string("false"));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/faq")).andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$").isEmpty());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/v1/source-review/faq/"+rightsFaqId).cookie(cookie).with(csrf())).andExpect(status().isNoContent());
        if (!real) {
            org.mockito.Mockito.reset(kure);
            configureKure(false);
            verifyReviewedChangeLifecycle(cookie, otherCookie, other.account().getId());
        }
    }

    private void verifyReviewedChangeLifecycle(Cookie cookie, Cookie ordinary, UUID owner) throws Exception {
        UUID doc = comparisonDocument(cookie, true,
                "<h2>제2조 접수 장소</h2><p>신청자는 지정 창구에서 서류를 제출해야 합니다.</p>",
                "<h2>제2조 접수 장소</h2><p>신청자는 전담 창구에서 서류를 제출해야 합니다.</p>", owner);
        String reports = "/api/v1/information-evidence-snapshots/reports/";
        var notice = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(reports+"unread-changes").cookie(ordinary);
        UUID report = jdbc.queryForObject("""
                SELECT r.id FROM document_claim_report r JOIN document_claim_snapshot s ON r.snapshot_id=s.id
                WHERE r.account_id=? AND s.question='합성 변경 검토 기록'
                """,UUID.class,owner);
        var list = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/information-evidence-snapshots/reports").cookie(ordinary);
        String row = "$[?(@.reportId == '" + report + "')]";
        var badge = org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(row+".hasEvidenceChange");
        var marked = org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[?(@.hasEvidenceChange == true)]");
        mvc.perform(list).andExpect(badge.value(org.hamcrest.Matchers.contains(false)));
        String detail = reports+report+"/changes";
        var getDetail = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(detail).cookie(ordinary);
        var empty = org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$").isEmpty();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(detail).cookie(cookie)).andExpect(status().isNotFound());
        var current = documents.findWithSourceRegistryById(doc).orElseThrow();
        String root = "/api/v1/source-review/document-claims/"+doc;
        String path = root+"/change-decisions";
        var json = tools.jackson.databind.json.JsonMapper.builder().build();
        var payload = changeRequest(doc);
        var get = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path)
                .cookie(cookie).param("expectedRawSha256",current.getRawSha256());
        mvc.perform(post(path).cookie(cookie).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(payload))).andExpect(status().isForbidden());
        mvc.perform(post(path).cookie(ordinary).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(payload))).andExpect(status().isForbidden());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path).cookie(ordinary)
                .param("expectedRawSha256",current.getRawSha256())).andExpect(status().isForbidden());
        payload.put("confirmedOneToOne",false);
        postChange(cookie,path,payload,409);
        payload.put("confirmedOneToOne",true);
        payload.put("expectedRawSha256","0".repeat(64));
        postChange(cookie,path,payload,409);
        payload.put("expectedRawSha256",current.getRawSha256());
        var selectedEligibility = org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                "$[?(@.entry.currentClaimId == '" + payload.get("currentClaimId") + "')].displayEligible");
        String prior = null;
        for (String decision : java.util.List.of("HOLD","NO_NOTICE","NOTIFY")) {
            payload.put("decision",decision);
            if (prior != null) payload.put("expectedDecisionId",prior);
            String first = postChange(cookie,path,payload,200);
            assertThat(postChange(cookie,path,payload,200)).isEqualTo(first);
            mvc.perform(notice).andExpect(status().isOk()).andExpect(empty);
            prior = first;
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reviewed_claim_change WHERE current_document_id=?",Integer.class,doc)).isEqualTo(3);
        mvc.perform(get).andExpect(status().isOk()).andExpect(selectedEligibility.value(org.hamcrest.Matchers.contains(false)));
        UUID ready = prepare(cookie,doc);
        run(cookie,ready,"build",204);
        run(cookie,ready,"activate",204);
        mvc.perform(get).andExpect(status().isOk()).andExpect(selectedEligibility.value(org.hamcrest.Matchers.contains(true)));
        var pathMatcher = org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[0].reportId").value(report.toString());
        mvc.perform(notice).andExpect(status().isOk()).andExpect(pathMatcher);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(reports+"unread-changes").cookie(cookie)).andExpect(empty);
        mvc.perform(getDetail).andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[0].comparison.previous.version").value(1))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[0].comparison.current.version").value(2));
        mvc.perform(list).andExpect(badge.value(org.hamcrest.Matchers.contains(true)));
        var secondPair = changeRequest(doc,"%지정 창구%","%전담 창구%");
        String secondDecision = postChange(cookie,path,secondPair,200);
        mvc.perform(getDetail).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.length()").value(2));
        mvc.perform(list).andExpect(marked.value(org.hamcrest.Matchers.hasSize(1)));
        mvc.perform(notice).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.length()").value(1));
        String receipt = detail+"/"+prior+"/read";
        mvc.perform(post(receipt).cookie(ordinary)).andExpect(status().isForbidden());
        mvc.perform(post(receipt).cookie(cookie).with(csrf())).andExpect(status().isNotFound());
        for (int attempt=0;attempt<2;attempt++) mvc.perform(post(receipt).cookie(ordinary).with(csrf())).andExpect(status().isNoContent());
        mvc.perform(notice).andExpect(pathMatcher);
        mvc.perform(post(detail+"/"+secondDecision+"/read").cookie(ordinary).with(csrf())).andExpect(status().isNoContent());
        mvc.perform(list).andExpect(badge.value(org.hamcrest.Matchers.contains(true)));
        secondPair.put("decision","NO_NOTICE");
        secondPair.put("expectedDecisionId",secondDecision);
        postChange(cookie,path,secondPair,200);
        mvc.perform(notice).andExpect(empty);
        mvc.perform(getDetail).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[0].readAt").isString());
        // Simulate an old grant without EXCERPT: the before text must disappear, the current evidence remains visible.
        UUID oldUsage = jdbc.queryForObject("""
                SELECT u.id FROM source_document_usage_review u JOIN source_document d ON d.id=u.source_document_id
                WHERE d.source_registry_id=? AND d.document_version=1 AND u.allowed_scope LIKE '%EXCERPT%'
                """,UUID.class,current.getSourceRegistry().getId());
        String reviseUsage = """
                INSERT INTO source_document_usage_review(id,source_document_id,document_version,raw_sha256,basis_url,allowed_scope,
                       privacy_reviewed,third_party_reviewed,decision,reviewer_account_id,reason,previous_review_id)
                SELECT ?,source_document_id,document_version,raw_sha256,basis_url,?,true,true,?,reviewer_account_id,'synthetic',id
                FROM source_document_usage_review WHERE id=?
                """;
        UUID holdUsage = UUID.randomUUID();
        jdbc.update(reviseUsage,holdUsage,"","HOLD",oldUsage);
        mvc.perform(getDetail).andExpect(empty);
        jdbc.update(reviseUsage,UUID.randomUUID(),"STORE,EXTRACT,REVIEW","ALLOWED",holdUsage);
        mvc.perform(getDetail).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[0].comparison.previous").doesNotExist())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[0].comparison.current.statement").isString());
        payload.put("decision","HOLD"); payload.remove("expectedDecisionId");
        postChange(cookie,path,payload,409);
        jdbc.update("""
                INSERT INTO document_change_observation(source_document_id,document_version,content_sha256,checked_at,last_result)
                VALUES (?,?,?,CURRENT_TIMESTAMP,'INCOMPARABLE')
                """,doc,current.getDocumentVersion(),current.getContentSha256());
        mvc.perform(get).andExpect(status().isOk()).andExpect(selectedEligibility.value(org.hamcrest.Matchers.contains(false)));
        payload.put("decision","NOTIFY"); payload.put("expectedDecisionId",prior);
        postChange(cookie,path,payload,409);
        mvc.perform(getDetail).andExpect(empty);
        jdbc.update("UPDATE document_change_observation SET last_result='UNCHANGED' WHERE source_document_id=?",doc);
        var oldDoc = jdbc.queryForMap("SELECT id,normalized_content FROM source_document WHERE source_registry_id=? AND document_version=1",current.getSourceRegistry().getId());
        jdbc.update("UPDATE source_document SET normalized_content=? WHERE id=?", "손상된 합성 판본", oldDoc.get("id"));
        postChange(cookie,path,payload,409);
        mvc.perform(get).andExpect(status().isOk()).andExpect(selectedEligibility.value(org.hamcrest.Matchers.contains(false)));
        mvc.perform(getDetail).andExpect(empty);
        jdbc.update("UPDATE source_document SET normalized_content=? WHERE id=?", oldDoc.get("normalized_content"),oldDoc.get("id"));
        String target = (String)payload.get("currentClaimId");
        mvc.perform(post(root+"/"+target+"/withdraw").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of("expectedRawSha256", current.getRawSha256())))).andExpect(status().isNoContent());
        mvc.perform(get).andExpect(status().isOk()).andExpect(selectedEligibility.value(org.hamcrest.Matchers.contains(false)));
        postChange(cookie,path,payload,409);
        mvc.perform(post(root+"/"+target+"/decision").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of("expectedRawSha256",current.getRawSha256(),"decision","APPROVE")))).andExpect(status().isNoContent());
        UUID replacement = prepare(cookie,doc);
        run(cookie,replacement,"build",204);
        run(cookie,replacement,"activate",204);
        mvc.perform(get).andExpect(status().isOk()).andExpect(selectedEligibility.value(org.hamcrest.Matchers.contains(false)));
        String latest = postChange(cookie,path,payload,200);
        assertThat(latest).isNotEqualTo(prior);
        mvc.perform(get).andExpect(status().isOk()).andExpect(selectedEligibility.value(org.hamcrest.Matchers.contains(true)));
        mvc.perform(notice).andExpect(pathMatcher);
        for (String choice : java.util.List.of("NO_NOTICE","HOLD")) {
            payload.put("expectedDecisionId",latest);
            payload.put("decision",choice);
            latest = postChange(cookie,path,payload,200);
            mvc.perform(notice).andExpect(empty);
            mvc.perform(getDetail).andExpect(empty);
            mvc.perform(list).andExpect(badge.value(org.hamcrest.Matchers.contains(false)));
        }
        payload.put("expectedDecisionId",latest);
        payload.put("decision","NOTIFY");
        String firstEdge = postChange(cookie,path,payload,200);
        mvc.perform(post(detail+"/"+firstEdge+"/read").cookie(ordinary).with(csrf())).andExpect(status().isNoContent());
        UUID third = thirdVersion(cookie,doc);
        mvc.perform(list).andExpect(badge.value(org.hamcrest.Matchers.contains(false)));
        mvc.perform(notice).andExpect(empty);
        mvc.perform(getDetail).andExpect(empty); // No historical metadata: v1 no longer grants EXCERPT.
        var onward = changeRequest(third,"%갱신 대상%","%연장 대상%");
        String thirdDecisions = "/api/v1/source-review/document-claims/"+third+"/change-decisions";
        String secondEdge = postChange(cookie,thirdDecisions,onward,200);
        mvc.perform(notice).andExpect(empty);
        UUID terminal = prepare(cookie,third);
        run(cookie,terminal,"build",204);
        run(cookie,terminal,"activate",204);
        mvc.perform(notice).andExpect(pathMatcher);
        var response = mvc.perform(getDetail).andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[0].comparison.previousVersion").value(1))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[0].comparison.previous").doesNotExist())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[0].comparison.current.version").value(3))
                .andReturn().getResponse();
        String chainKey = json.readTree(response.getContentAsString(StandardCharsets.UTF_8)).get(0).get("pathKey").asString();
        mvc.perform(post(detail+"/"+firstEdge+"/read").cookie(ordinary).with(csrf())).andExpect(status().isNotFound());
        mvc.perform(post(detail+"/"+chainKey+"/read").cookie(ordinary).with(csrf())).andExpect(status().isNoContent());
        mvc.perform(notice).andExpect(empty);
        mvc.perform(list).andExpect(badge.value(org.hamcrest.Matchers.contains(true)));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM report_change_read WHERE report_id=? AND decision_id IN (?,?)",
                Integer.class,report,UUID.fromString(firstEdge),UUID.fromString(secondEdge))).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT i.document_version FROM document_claim_snapshot_item i JOIN document_claim_report r ON r.snapshot_id=i.snapshot_id WHERE r.id=?",
                Integer.class,report)).containsOnly(1);
        jdbc.update("UPDATE document_change_observation SET last_result='INCOMPARABLE' WHERE source_document_id=?",doc);
        mvc.perform(getDetail).andExpect(empty);
        jdbc.update("UPDATE document_change_observation SET last_result='UNCHANGED' WHERE source_document_id=?",doc);
        // A superseded intermediate must still have its original approval and intact extraction.
        var middle = documents.findWithSourceRegistryById(doc).orElseThrow();
        jdbc.update("UPDATE source_document SET normalized_content=? WHERE id=?","손상된 합성 본문",doc);
        mvc.perform(getDetail).andExpect(empty);
        jdbc.update("UPDATE source_document SET normalized_content=? WHERE id=?",middle.getNormalizedContent(),doc);
        jdbc.update("UPDATE source_chunk SET review_status='REJECTED' WHERE id=(SELECT source_chunk_id FROM source_document_claim WHERE candidate_id=?)",target);
        mvc.perform(getDetail).andExpect(empty);
        jdbc.update("UPDATE source_chunk SET review_status='APPROVED' WHERE id=(SELECT source_chunk_id FROM source_document_claim WHERE candidate_id=?)",target);
        mvc.perform(getDetail).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[0].comparison.current.version").value(3));
        onward.put("expectedDecisionId",secondEdge);
        onward.put("decision","NO_NOTICE");
        String bridge = postChange(cookie,thirdDecisions,onward,200);
        mvc.perform(notice).andExpect(empty);
        mvc.perform(getDetail).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[0].comparison.current.version").value(3))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$[0].readAt").isString());
        onward.put("expectedDecisionId",bridge);
        onward.put("decision","HOLD");
        String held = postChange(cookie,thirdDecisions,onward,200);
        mvc.perform(getDetail).andExpect(empty);
        mvc.perform(post(detail+"/"+chainKey+"/read").cookie(ordinary).with(csrf())).andExpect(status().isNotFound());
        onward.put("expectedDecisionId",held);
        onward.put("decision","NOTIFY");
        String reconfirmed = postChange(cookie,thirdDecisions,onward,200);
        mvc.perform(notice).andExpect(pathMatcher);
        // Represent an unresolved alternative with the same predecessor. Even the otherwise valid path must stop.
        jdbc.update("""
                INSERT INTO reviewed_claim_change(id,previous_document_id,current_document_id,previous_version,current_version,
                    previous_claim_id,current_claim_id,previous_raw_sha256,current_raw_sha256,decision,reviewer_id)
                SELECT ?,c.previous_document_id,c.current_document_id,c.previous_version,c.current_version,c.previous_claim_id,
                    (SELECT candidate_id FROM source_document_claim WHERE source_document_id=c.current_document_id
                        AND candidate_id<>c.current_claim_id ORDER BY candidate_id LIMIT 1),
                    c.previous_raw_sha256,c.current_raw_sha256,'HOLD',c.reviewer_id FROM reviewed_claim_change c WHERE c.id=?
                """,UUID.randomUUID(),UUID.fromString(reconfirmed));
        mvc.perform(notice).andExpect(empty);
        mvc.perform(getDetail).andExpect(empty);
        String extra = "<p>추가 대출 신청자는 지정된 서류를 제출해야 합니다.</p>";
        for (boolean split : java.util.List.of(true,false)) {
            UUID ambiguous = comparisonDocument(cookie,false,split ? "" : extra,split ? extra : "");
            var ambiguousPair = changeRequest(ambiguous);
            assertThat(postChange(cookie,"/api/v1/source-review/document-claims/"+ambiguous+"/change-decisions",ambiguousPair,409))
                    .contains("CLAIM_CHANGE_AMBIGUOUS");
            ambiguousPair.put("decision","HOLD");
            postChange(cookie,"/api/v1/source-review/document-claims/"+ambiguous+"/change-decisions",ambiguousPair,200);
            ambiguousPair.put("previousClaimId",payload.get("previousClaimId"));
            postChange(cookie,"/api/v1/source-review/document-claims/"+ambiguous+"/change-decisions",ambiguousPair,409);
        }
    }

    private java.util.Map<String,Object> changeRequest(UUID doc) {
        return changeRequest(doc,"%일부 상품%","%갱신%");
    }

    private java.util.Map<String,Object> changeRequest(UUID doc,String oldPattern,String newPattern) {
        var pair = jdbc.queryForMap("""
                SELECT v.previous_candidate_id,c.candidate_id,c.raw_sha256 FROM source_claim_version_comparison v
                JOIN source_document_claim c ON c.source_document_id=v.current_document_id
                JOIN source_chunk s ON s.id=c.source_chunk_id
                JOIN source_document_claim p ON p.candidate_id=v.previous_candidate_id
                JOIN source_chunk old ON old.id=p.source_chunk_id
                WHERE v.current_document_id=? AND v.current_candidate_id IS NULL
                  AND s.body LIKE ? AND old.body LIKE ?
                """,doc,newPattern,oldPattern);
        return new java.util.HashMap<>(java.util.Map.of("previousClaimId",pair.get("previous_candidate_id"),
                "currentClaimId",pair.get("candidate_id"),"expectedRawSha256",pair.get("raw_sha256"),
                "decision","NOTIFY","confirmedOneToOne",true));
    }

    private String postChange(Cookie cookie,String path,java.util.Map<String,Object> payload,int statusCode) throws Exception {
        var json = tools.jackson.databind.json.JsonMapper.builder().build();
        return mvc.perform(post(path).cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(payload)))
                .andExpect(status().is(statusCode)).andReturn().getResponse().getContentAsString().replace("\"","");
    }

    private Fixture createClaim(Cookie cookie, String text) throws Exception {
        return createClaim(cookie, text, false);
    }
    private Fixture createClaim(Cookie cookie, String text, boolean externalAi) throws Exception {
        UUID registry = UUID.randomUUID(); String url = "https://synthetic.invalid/" + registry;
        jdbc.update("INSERT INTO official_source_domain(domain,organization_name) VALUES ('synthetic.invalid','Synthetic') ON CONFLICT DO NOTHING");
        jdbc.update("INSERT INTO source_registry(id,source_key,organization_name,official_domain,canonical_url,acquisition_type) VALUES (?,?,'Synthetic','synthetic.invalid',?,'HTML')", registry, "batch-" + registry, url);
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        var parsed = new SourceIngestionData.Parsed(url, "합성 테스트 " + text.substring(0, 5), null, OffsetDateTime.now(ZoneOffset.UTC), "text/plain;charset=UTF-8", null, null,
                SourceHashing.sha256(bytes), SourceHashing.sha256(text), bytes, text);
        writer.saveIfCurrent(SourceIngestionData.Snapshot.from(registries.findById(registry).orElseThrow()), parsed);
        var doc = documents.findBySourceRegistry_IdAndStatus(registry, SourceDocumentStatus.ACTIVE).orElseThrow();
        String root = "/api/v1/source-review/document-claims/" + doc.getId();
        String usage = "{\"expectedRawSha256\":\"" + doc.getRawSha256() + "\",\"documentVersion\":1,\"basisUrl\":\"" + url + "\",\"scopes\":[\"STORE\",\"EXTRACT\",\"REVIEW\",\"SEARCH\",\"EXCERPT\"],\"privacyReviewed\":true,\"thirdPartyReviewed\":true,\"decision\":\"ALLOWED\",\"reason\":\"synthetic\"}";
        if (externalAi) usage = usage.replace("\"EXCERPT\"", "\"EXCERPT\",\"EXTERNAL_AI\"");
        mvc.perform(post(root + "/usage-review").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(usage)).andExpect(status().isOk());
        mvc.perform(post(root + "/prepare").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{\"expectedRawSha256\":\"" + doc.getRawSha256() + "\"}")).andExpect(status().isOk());
        String candidate = jdbc.queryForObject("SELECT candidate_id FROM source_document_claim WHERE source_document_id=? AND hold=false LIMIT 1", String.class, doc.getId());
        UUID chunk = jdbc.queryForObject("SELECT source_chunk_id FROM source_document_claim WHERE candidate_id=?", UUID.class, candidate);
        mvc.perform(post(root + "/" + candidate + "/decision").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedRawSha256\":\"" + doc.getRawSha256() + "\",\"decision\":\"APPROVE\"}")).andExpect(status().isNoContent());
        return new Fixture(doc.getId(), candidate, chunk, doc.getRawSha256());
    }
    private UUID addLegacyClaim(Cookie cookie, Fixture fixture) throws Exception {
        var doc = documents.findWithSourceRegistryById(fixture.document()).orElseThrow();
        var old = new GenericClaimEvidenceBundle().prepare(doc, "generic-claim-v1").getFirst();
        var chunk = chunkPersistence.saveIfAbsent(doc, new SourceChunkData.Definition(old.extractorVersion(), "{}", 0, old.body(), null, null, null,
                "normalized-content:utf16:" + old.start() + "-" + old.end(), old.start(), old.end(), "{}"));
        UUID review = UUID.randomUUID();
        jdbc.update("INSERT INTO source_applicability_review(id,source_document_id,reviewed_raw_sha256,scope_kind,review_target_kind,review_status,condition_required,exception_required,temporal_policy) VALUES (?,?,?,'COMMON','DOCUMENT_CLAIM','PENDING',false,false,'HOLD')", review, fixture.document(), fixture.hash());
        jdbc.update("INSERT INTO source_applicability_chunk(review_id,source_document_id,source_chunk_id,evidence_role) VALUES (?,?,?,'SUPPORT')", review, fixture.document(), chunk.getId());
        jdbc.update("INSERT INTO source_document_claim(candidate_id,source_document_id,document_version,raw_sha256,content_sha256,extractor_version,review_id,source_chunk_id,context_start,context_end,hold,hold_reason) VALUES (?,?,?,?,?,?,?,?,?,?,false,'')", old.candidateId(), fixture.document(), 1, fixture.hash(), doc.getContentSha256(), old.extractorVersion(), review, chunk.getId(), old.context().start(), old.context().end());
        mvc.perform(post("/api/v1/source-review/document-claims/" + fixture.document() + "/" + old.candidateId() + "/decision").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedRawSha256\":\"" + fixture.hash() + "\",\"decision\":\"APPROVE\"}")).andExpect(status().isNoContent());
        return chunk.getId();
    }
    private UUID prepareVersion(Cookie cookie, UUID doc, String version) throws Exception {
        String body = "{\"documentIds\":[\"" + doc + "\"],\"versions\":{\"" + doc + "\":\"" + version + "\"}}";
        String response = mvc.perform(post("/api/v1/source-review/document-claims/batch-ready").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return UUID.fromString(response.replace("\"", ""));
    }
    private UUID prepare(Cookie cookie, UUID... docs) throws Exception {
        String ids = java.util.Arrays.stream(docs).map(id -> "\"" + id + "\"").collect(java.util.stream.Collectors.joining(","));
        String response = mvc.perform(post("/api/v1/source-review/document-claims/batch-ready").cookie(cookie).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"documentIds\":[" + ids + "]}")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return UUID.fromString(response.replace("\"", ""));
    }
    private void run(Cookie cookie, UUID id, String action, int expected) throws Exception {
        mvc.perform(post("/api/v1/source-review/document-claims/batch-ready/" + id + "/" + action).cookie(cookie).with(csrf())).andExpect(status().is(expected));
    }
    private record Fixture(UUID document, String candidate, UUID chunk, String hash) {}
}
