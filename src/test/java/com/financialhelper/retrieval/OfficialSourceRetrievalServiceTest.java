package com.financialhelper.retrieval;

import com.financialhelper.source.ActiveRetrievalGenerationPersistenceService;
import com.financialhelper.source.RetrievalGeneration;
import com.financialhelper.source.RetrievalGenerationStatus;
import com.financialhelper.source.SourceChunk;
import com.financialhelper.source.SourceChunkRepository;
import com.financialhelper.source.SourceChunkReviewStatus;
import com.financialhelper.source.SourceDocument;
import com.financialhelper.source.SourceDocumentStatus;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.mock;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;

@ExtendWith(MockitoExtension.class)
class OfficialSourceRetrievalServiceTest {
    @Mock private ActiveRetrievalGenerationPersistenceService activeGeneration;
    @Mock private RetrievalCorpusSnapshotService corpusSnapshot;
    @Mock private SourceKeywordSearchService keywordSearch;
    @Mock private KureRuntimeClient kureRuntime;
    @Mock private SourceChunkRepository sourceChunkRepository;

    private OfficialSourceRetrievalService service;

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.lenient().when(activeGeneration.currentId()).thenAnswer(invocation ->
                activeGeneration.current().map(RetrievalGeneration::getId));
        org.mockito.Mockito.lenient().when(corpusSnapshot.readyChunks(org.mockito.ArgumentMatchers.any(UUID.class), org.mockito.ArgumentMatchers.anySet()))
                .thenAnswer(invocation -> {
                    java.util.Set<UUID> ids = invocation.getArgument(1);
                    return corpusSnapshot.readyChunks(invocation.getArgument(0, UUID.class)).stream()
                            .filter(chunk -> ids.contains(chunk.sourceChunkId())).toList();
                });
        service = new OfficialSourceRetrievalService(
                activeGeneration, corpusSnapshot, keywordSearch,
                kureRuntime, sourceChunkRepository);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', value = {
            "가상상품 수수료가 있나요?|기존 수수료를 비교하세요.|다른상품|서류를 제출하세요.|CONTEXT_ANCHOR_MISMATCH",
            "가상상품 한도는?|운전자금은 2억 원 이하입니다.|가상상품|한도 변경은 3월에 공지합니다.|AMOUNT_EXPRESSION_MISSING"
    })
    void observesBothBranchesAndPreFilterRanksInOneProductRequest(String question, String acceptedBody, String otherTitle,
            String rejectedBody, DocumentClaimRelevance.Reason rejection) {
        var id = UUID.randomUUID();
        var keep = UUID.randomUUID();
        var drop = UUID.randomUUID();
        var gen = mock(RetrievalGeneration.class);
        when(gen.getId()).thenReturn(id);
        when(gen.getStatus()).thenReturn(RetrievalGenerationStatus.READY);
        when(activeGeneration.current()).thenReturn(Optional.of(gen));
        var document = UUID.randomUUID();
        var relevant = new RetrievalCorpusSnapshotService.EligibleChunk(keep, acceptedBody, document, 1,
                null, null, "{}", "합성 기관", "가상상품", null, null, null, "loc", "url", "fixture", null, true);
        var unrelated = new RetrievalCorpusSnapshotService.EligibleChunk(drop, rejectedBody, UUID.randomUUID(), 1,
                null, null, "{}", "합성 기관", otherTitle, null, null, null, "loc", "url", "fixture", null, true);
        when(corpusSnapshot.readyChunks(id)).thenReturn(List.of(relevant, unrelated));
        when(kureRuntime.query(new KureRuntimeClient.KureRuntimeQueryRequest(id, question, 100, java.util.Set.of(keep, drop))))
                .thenReturn(new KureRuntimeClient.KureRuntimeQueryResult(id, List.of(
                        new KureRuntimeClient.KureRuntimeQueryResult.Hit(drop, 1, .9, id),
                        new KureRuntimeClient.KureRuntimeQueryResult.Hit(keep, 2, .7, id))));
        var chunk = mock(SourceChunk.class);
        when(chunk.getId()).thenReturn(keep);
        when(keywordSearch.searchDocumentClaims(question, 100, id)).thenReturn(List.of(chunk));
        var snapshots = mock(DocumentClaimSnapshotService.class);
        // Snapshot validation can invalidate a FOUND retrieval. Observe the actual downstream response.
        when(snapshots.preview(org.mockito.ArgumentMatchers.argThat(r -> r.status() == RetrievalStatus.FOUND),
                org.mockito.ArgumentMatchers.eq(question))).thenReturn(new DocumentClaimSnapshotService.Response(null, "STALE", List.of()));
        var ids = java.util.Map.of(keep, "a".repeat(64), drop, "b".repeat(64));
        var request = new DocumentClaimSnapshotController.Request(question);
        var controller = controller(snapshots);
        var trace = DocumentSearchTrace.observe(controller, request, id, ids);
        assertThat(trace.generation()).isEqualTo(id);
        assertThat(trace.eligible()).extracting(DocumentSearchTrace.ClaimChunk::chunk).containsExactly(keep, drop);
        assertThat(trace.keyword().ranks()).containsExactly(new DocumentSearchTrace.Rank(1, trace.eligible().getFirst()));
        assertThat(trace.semantic().ranks()).containsExactly(new DocumentSearchTrace.Rank(1, trace.eligible().getLast()),
                new DocumentSearchTrace.Rank(2, trace.eligible().getFirst()));
        assertThat(trace.rrf()).isEqualTo(trace.eligible());
        assertThat(trace.accepted()).containsExactly(trace.eligible().getFirst());
        assertThat(trace.excluded()).containsExactly(trace.eligible().getLast());
        assertThat(trace.decisions()).containsExactly(
                new DocumentSearchTrace.Decision(keep, DocumentClaimRelevance.Reason.PURPOSE_MATCH),
                new DocumentSearchTrace.Decision(drop, rejection));
        var ordinary = service.searchDocumentClaims(question);
        assertThat(ordinary.candidates()).extracting(OfficialEvidenceCandidate::sourceChunkId)
                .containsExactlyElementsOf(trace.accepted().stream().map(DocumentSearchTrace.ClaimChunk::chunk).toList());
        assertThat(trace.events()).isEmpty();
        assertThat(trace.productStatus()).isEqualTo(controller.search(request, new org.springframework.mock.web.MockHttpServletResponse()).status())
                .isEqualTo("STALE");
        assertThat(trace.evidence()).isEmpty();

        when(kureRuntime.query(org.mockito.ArgumentMatchers.any())).thenThrow(new RuntimeException(new java.net.http.HttpTimeoutException("fixture")));
        var timeout = DocumentSearchTrace.observe(controller, request, id, ids);
        assertThat(timeout.semantic().failure()).isEqualTo(DocumentSearchStages.Failure.TIMEOUT);
        assertThat(timeout.keyword().failure()).isEqualTo(DocumentSearchStages.Failure.NONE);
    }

    @Test
    void missingGenerationLeavesUnvisitedStagesUnobserved() {
        var trace = DocumentSearchTrace.observe(controller(new DocumentClaimSnapshotService(null, null, null)),
                new DocumentClaimSnapshotController.Request("합성 질문"), UUID.randomUUID(), java.util.Map.of());
        assertThat(trace.productStatus()).isEqualTo("NO_MATCH");
        assertThat(trace.eligible()).isNull();
        assertThat(trace.rrf()).isNull();
    }

    private DocumentClaimSnapshotController controller(DocumentClaimSnapshotService snapshots) {
        var properties = mock(com.financialhelper.account.AccountProperties.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        when(properties.limits().maxSituationCharacters()).thenReturn(1000);
        return new DocumentClaimSnapshotController(service, snapshots, mock(com.financialhelper.account.AccountSessionService.class),
                properties, null, null);
    }

    @Test
    void generationSwitchDuringSearchReturnsUnavailableWithoutEvidence() {
        UUID generationId = UUID.randomUUID(), chunkId = UUID.randomUUID();
        var generation = mock(RetrievalGeneration.class);
        when(generation.getId()).thenReturn(generationId);
        when(generation.getStatus()).thenReturn(RetrievalGenerationStatus.READY);
        when(activeGeneration.current()).thenReturn(Optional.of(generation));
        org.mockito.Mockito.doReturn(Optional.of(UUID.randomUUID())).when(activeGeneration).currentId();
        var claim = new RetrievalCorpusSnapshotService.EligibleChunk(chunkId, "합성 대출은 신청할 수 있습니다.", UUID.randomUUID(), 1,
                null, null, "{}", "합성 기관", "합성 대출", null, null, null, "loc", "url", "fixture", null, true);
        when(corpusSnapshot.readyChunks(generationId)).thenReturn(List.of(claim));
        when(kureRuntime.query(org.mockito.ArgumentMatchers.any())).thenReturn(new KureRuntimeClient.KureRuntimeQueryResult(generationId, List.of()));
        var result = service.searchDocumentClaims("합성 대출 신청");
        assertThat(result.status()).isEqualTo(RetrievalStatus.TEMPORARILY_UNAVAILABLE);
        assertThat(result.candidates()).isEmpty();
        assertThat(result.coverageGaps()).contains("EVIDENCE_CHANGED_DURING_SEARCH");
        var observer = mock(DocumentSearchStages.class);
        assertThat(service.searchDocumentClaims("합성 대출 신청", observer).status()).isEqualTo(result.status());
        org.mockito.Mockito.verify(observer).event(DocumentSearchStages.Event.ACTIVE_GENERATION_CHANGED, null);
    }

    @Test
    void comparisonIncludesBothNamedSubjectsWhenOneIsSemanticOnly() {
        UUID generationId = UUID.randomUUID(), firstId = UUID.randomUUID(), secondId = UUID.randomUUID();
        var generation = mock(RetrievalGeneration.class);
        when(generation.getId()).thenReturn(generationId);
        when(generation.getStatus()).thenReturn(RetrievalGenerationStatus.READY);
        when(activeGeneration.current()).thenReturn(Optional.of(generation));
        var first = new RetrievalCorpusSnapshotService.EligibleChunk(firstId, "신청할 수 있습니다.", UUID.randomUUID(), 1,
                null, null, "{}", "합성 기관", "초록계좌 안내", null, null, null, "loc", "url", "fixture", null, true);
        var second = new RetrievalCorpusSnapshotService.EligibleChunk(secondId, "해제할 수 있습니다.", UUID.randomUUID(), 1,
                null, null, "{}", "합성 기관", "보라계좌 안내", null, null, null, "loc", "url", "fixture", null, true);
        when(corpusSnapshot.readyChunks(generationId)).thenReturn(List.of(first, second));
        when(kureRuntime.query(org.mockito.ArgumentMatchers.any())).thenReturn(new KureRuntimeClient.KureRuntimeQueryResult(
                generationId, List.of(new KureRuntimeClient.KureRuntimeQueryResult.Hit(firstId, 1, 0.8, generationId),
                        new KureRuntimeClient.KureRuntimeQueryResult.Hit(secondId, 2, 0.7, generationId))));
        var keyword = mock(SourceChunk.class);
        when(keyword.getId()).thenReturn(firstId);
        when(keywordSearch.searchDocumentClaims(anyString(), anyInt(), org.mockito.ArgumentMatchers.any(UUID.class))).thenReturn(List.of(keyword));
        var result = service.searchDocumentClaims("초록계좌와 보라계좌 차이");
        assertThat(result.status()).isEqualTo(RetrievalStatus.FOUND);
        assertThat(result.candidates()).extracting(OfficialEvidenceCandidate::sourceChunkId).containsExactlyInAnyOrder(firstId, secondId);
    }

    @Test
    void ambiguousSingleTermWithMultipleClaimsRequiresClarification() {
        UUID generationId = UUID.randomUUID(), firstId = UUID.randomUUID(), secondId = UUID.randomUUID();
        var generation = mock(RetrievalGeneration.class);
        when(generation.getId()).thenReturn(generationId);
        when(generation.getStatus()).thenReturn(RetrievalGenerationStatus.READY);
        when(activeGeneration.current()).thenReturn(Optional.of(generation));
        var first = new RetrievalCorpusSnapshotService.EligibleChunk(firstId, "합성 첫 근거", UUID.randomUUID(), 1,
                null, null, "{}", "합성 기관", "문서 A", null, null, null, "loc", "url", "fixture", null, true);
        var second = new RetrievalCorpusSnapshotService.EligibleChunk(secondId, "합성 둘째 근거", UUID.randomUUID(), 1,
                null, null, "{}", "합성 기관", "문서 B", null, null, null, "loc", "url", "fixture", null, true);
        when(corpusSnapshot.readyChunks(generationId)).thenReturn(List.of(first, second));
        when(kureRuntime.query(org.mockito.ArgumentMatchers.any())).thenReturn(new KureRuntimeClient.KureRuntimeQueryResult(generationId, List.of()));
        var firstChunk = mock(SourceChunk.class);
        var secondChunk = mock(SourceChunk.class);
        when(firstChunk.getId()).thenReturn(firstId);
        when(secondChunk.getId()).thenReturn(secondId);
        when(keywordSearch.searchDocumentClaims(anyString(), anyInt(), org.mockito.ArgumentMatchers.any(UUID.class))).thenReturn(List.of(firstChunk, secondChunk));
        var ambiguous = service.searchDocumentClaims("기존");
        assertThat(ambiguous.status()).isEqualTo(RetrievalStatus.NEEDS_CLARIFICATION);
        assertThat(ambiguous.candidates()).extracting(OfficialEvidenceCandidate::sourceChunkId)
                .containsExactlyInAnyOrder(firstId, secondId);
        assertThat(ambiguous.coverageGaps()).contains("QUESTION_SCOPE_UNCLEAR");
        var observer = mock(DocumentSearchStages.class);
        var observed = service.searchDocumentClaims("기존", observer);
        assertThat(observed.status()).isEqualTo(ambiguous.status());
        assertThat(observed.candidates()).extracting(OfficialEvidenceCandidate::sourceChunkId)
                .containsExactlyElementsOf(ambiguous.candidates().stream().map(OfficialEvidenceCandidate::sourceChunkId).toList());
        org.mockito.Mockito.verify(observer).event(DocumentSearchStages.Event.AMBIGUOUS_SCOPE, null);
        assertThat(service.searchDocumentClaims("?기존!").status()).isEqualTo(RetrievalStatus.NEEDS_CLARIFICATION);
        var contextual = service.searchDocumentClaims("합성 상품 기존 조건");
        assertThat(contextual.status()).isEqualTo(RetrievalStatus.NEEDS_CLARIFICATION);
        assertThat(contextual.candidates()).hasSize(2);
        when(kureRuntime.query(org.mockito.ArgumentMatchers.any())).thenThrow(new IllegalStateException("synthetic outage"));
        var outage = service.searchDocumentClaims("기존");
        assertThat(outage.status()).isEqualTo(RetrievalStatus.TEMPORARILY_UNAVAILABLE);
        assertThat(outage.coverageGaps()).contains("SEMANTIC_BRANCH_UNAVAILABLE");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', value = {
            "기존 수수료를 비교하세요.|가상상품 수수료가 있나요?|다른상품 수수료가 있나요?",
            "가상상품 가입 신청은 창구에서 합니다.|가상상품 가입 신청 방법은?|가상상품 이용 중 어느 서식으로 환급 신청을 하나요?"
    })
    void semanticOnlyClaimMustMatchTitleScopeAndClaimPurpose(String body, String supported, String unsupported) {
        UUID generationId = UUID.randomUUID(), chunkId = UUID.randomUUID();
        var generation = mock(RetrievalGeneration.class);
        when(generation.getId()).thenReturn(generationId);
        when(generation.getStatus()).thenReturn(RetrievalGenerationStatus.READY);
        when(activeGeneration.current()).thenReturn(Optional.of(generation));
        var chunk = new RetrievalCorpusSnapshotService.EligibleChunk(chunkId, body, UUID.randomUUID(), 1,
                null, null, "{}", "합성 기관", "가상상품 안내", null, null, null, "loc", "url", "fixture", null, true);
        when(corpusSnapshot.readyChunks(generationId)).thenReturn(List.of(chunk));
        when(kureRuntime.query(org.mockito.ArgumentMatchers.any())).thenReturn(new KureRuntimeClient.KureRuntimeQueryResult(
                generationId, List.of(new KureRuntimeClient.KureRuntimeQueryResult.Hit(chunkId, 1, 0.8, generationId))));
        when(keywordSearch.searchDocumentClaims(anyString(), anyInt(), org.mockito.ArgumentMatchers.any(UUID.class))).thenReturn(List.of());
        assertThat(service.searchDocumentClaims(supported).status()).isEqualTo(RetrievalStatus.FOUND);
        var miss = service.searchDocumentClaims(unsupported);
        assertThat(miss.status()).isEqualTo(RetrievalStatus.NO_MATCH);
        assertThat(miss.candidates()).isEmpty();
        var observer = mock(DocumentSearchStages.class);
        var ids = java.util.Set.of(chunkId);
        org.mockito.Mockito.doReturn(List.of(), List.of(chunk), List.of()).when(corpusSnapshot).readyChunks(generationId, ids);
        assertThat(service.searchDocumentClaims(supported, observer).status()).isEqualTo(RetrievalStatus.NO_MATCH);
        org.mockito.Mockito.verify(observer).event(DocumentSearchStages.Event.READY_RECHECK_DROPPED, chunkId);
        assertThat(service.searchDocumentClaims(supported, observer).status()).isEqualTo(RetrievalStatus.TEMPORARILY_UNAVAILABLE);
        org.mockito.Mockito.verify(observer).event(DocumentSearchStages.Event.FINAL_READY_RECHECK_FAILED, chunkId);
    }

    @Test
    void documentClaimSemanticOnlyIsNotAdoptedAsAnswerEvidence() {
        UUID generationId = UUID.randomUUID(), chunkId = UUID.randomUUID();
        var generation = mock(RetrievalGeneration.class);
        when(generation.getId()).thenReturn(generationId);
        when(generation.getStatus()).thenReturn(RetrievalGenerationStatus.READY);
        when(activeGeneration.current()).thenReturn(Optional.of(generation));
        var chunk = new RetrievalCorpusSnapshotService.EligibleChunk(chunkId, "합성 근거", UUID.randomUUID(), 1,
                null, null, "{}", "합성 기관", "합성 문서", null, null, null, "loc", "url", "fixture", null, true);
        when(corpusSnapshot.readyChunks(generationId)).thenReturn(List.of(chunk));
        when(kureRuntime.query(org.mockito.ArgumentMatchers.any())).thenReturn(new KureRuntimeClient.KureRuntimeQueryResult(
                generationId, List.of(new KureRuntimeClient.KureRuntimeQueryResult.Hit(chunkId, 1, 0.8, generationId))));
        when(keywordSearch.searchDocumentClaims(anyString(), anyInt(), org.mockito.ArgumentMatchers.any(UUID.class))).thenReturn(List.of());
        var result = service.searchDocumentClaims("무관한 합성 질문");
        assertThat(result.status()).isIn(RetrievalStatus.NO_MATCH, RetrievalStatus.NEEDS_CLARIFICATION);
        assertThat(result.status()).isNotEqualTo(RetrievalStatus.FOUND);
        assertThat(result.coverageGaps()).contains("SEMANTIC_RELEVANCE_UNCONFIRMED");
    }

    @Test
    void documentClaimKeywordFailureIsUnavailableNotAnAbsenceConclusion() {
        UUID generationId = UUID.randomUUID(), chunkId = UUID.randomUUID();
        var generation = mock(RetrievalGeneration.class);
        when(generation.getId()).thenReturn(generationId);
        when(generation.getStatus()).thenReturn(RetrievalGenerationStatus.READY);
        when(activeGeneration.current()).thenReturn(Optional.of(generation));
        var chunk = new RetrievalCorpusSnapshotService.EligibleChunk(chunkId, "합성 근거", UUID.randomUUID(), 1,
                null, null, "{}", "합성 기관", "합성 문서", null, null, null, "loc", "url", "fixture", null, true);
        when(corpusSnapshot.readyChunks(generationId)).thenReturn(List.of(chunk));
        when(kureRuntime.query(org.mockito.ArgumentMatchers.any())).thenReturn(new KureRuntimeClient.KureRuntimeQueryResult(
                generationId, List.of(new KureRuntimeClient.KureRuntimeQueryResult.Hit(chunkId, 1, 0.8, generationId))));
        when(keywordSearch.searchDocumentClaims(anyString(), anyInt(), org.mockito.ArgumentMatchers.any(UUID.class))).thenThrow(new IllegalStateException("synthetic failure"));
        var result = service.searchDocumentClaims("합성 질문");
        assertThat(result.status()).isEqualTo(RetrievalStatus.TEMPORARILY_UNAVAILABLE);
        assertThat(result.coverageGaps()).contains("KEYWORD_BRANCH_UNAVAILABLE");
    }

    @Test
    void rightsLostDuringRetrievalAreRemovedBeforeResponse() {
        UUID generationId = UUID.randomUUID(), chunkId = UUID.randomUUID();
        RetrievalGeneration generation = mock(RetrievalGeneration.class);
        when(generation.getId()).thenReturn(generationId);
        when(generation.getStatus()).thenReturn(RetrievalGenerationStatus.READY);
        when(activeGeneration.current()).thenReturn(Optional.of(generation));
        var initial = new RetrievalCorpusSnapshotService.EligibleChunk(chunkId, "합성 안내", UUID.randomUUID(), 1,
                null, null, "{}", "금융위원회", "합성", null, null, null, "loc", "url");
        when(corpusSnapshot.readyChunks(generationId)).thenReturn(List.of(initial), List.of());
        when(kureRuntime.query(org.mockito.ArgumentMatchers.any())).thenReturn(new KureRuntimeClient.KureRuntimeQueryResult(
                generationId, List.of(new KureRuntimeClient.KureRuntimeQueryResult.Hit(chunkId, 1, 1.0, generationId))));
        when(keywordSearch.searchApproved(anyString(), anyInt())).thenReturn(List.of());
        var response = service.search(new OfficialSearchRequest("안내", null, "금융위원회", null, null, List.of(), 10));
        assertThat(response.candidates()).isEmpty();
        assertThat(response.coverageGaps()).contains("EVIDENCE_NO_LONGER_AVAILABLE");
    }

    @Test
    void missing_institution_is_a_clarification_not_a_corpus_gap() {
        OfficialSearchResponse response = service.search(new OfficialSearchRequest(
                "분실 카드", "CARD", null, "신용카드", null, List.of(), 10));

        assertThat(response.status()).isEqualTo(RetrievalStatus.NEEDS_CLARIFICATION);
        assertThat(response.missingFacts()).containsExactly("INSTITUTION");
        assertThat(response.coverageGaps()).isEmpty();
    }

    @Test
    void candidate_only_search_does_not_issue_a_reusable_unbound_context() {
        OfficialSearchResponse response = service.searchCandidates(new OfficialSearchRequest(
                "공식 정보", "CARD", null, "신용카드", null, List.of(), 10));

        assertThat(response.status()).isEqualTo(RetrievalStatus.NEEDS_CLARIFICATION);
        assertThatThrownBy(() -> service.getPassages(response.searchId(), List.of(UUID.randomUUID())))
                .isInstanceOf(UnknownRetrievalCandidateException.class);
    }

    @Test
    void arbitrary_candidate_ids_are_rejected() {
        UUID searchId = UUID.randomUUID();
        assertThatThrownBy(() -> service.getPassages(searchId, List.of(UUID.randomUUID())))
                .isInstanceOf(UnknownRetrievalCandidateException.class);
    }

    @Test
    void no_active_generation_is_reported_as_a_coverage_gap() {
        when(activeGeneration.current()).thenReturn(Optional.empty());

        OfficialSearchResponse response = service.search(new OfficialSearchRequest(
                "분실 카드", "CARD", "KB국민카드", "신용카드", null, List.of(), 10));

        assertThat(response.status()).isEqualTo(RetrievalStatus.NO_MATCH);
        assertThat(response.coverageGaps()).containsExactly("NO_ACTIVE_READY_GENERATION");
    }

    @Test
    void one_branch_failure_returns_available_evidence_as_degraded() {
        UUID generationId = UUID.randomUUID();
        UUID chunkId = UUID.randomUUID();
        RetrievalGeneration generation = mock(RetrievalGeneration.class);
        SourceChunk chunk = mock(SourceChunk.class);
        when(generation.getId()).thenReturn(generationId);
        when(generation.getStatus()).thenReturn(RetrievalGenerationStatus.READY);
        when(activeGeneration.current()).thenReturn(Optional.of(generation));
        when(corpusSnapshot.readyChunks(generationId)).thenReturn(List.of(
                new RetrievalCorpusSnapshotService.EligibleChunk(
                        chunkId, "KB국민카드 신용카드 분실 안내", UUID.randomUUID(), 1,
                        LocalDate.of(2025, 1, 1), null,
                        "{}", "㈜KB국민카드", "분실 안내", "분실", "제1조", "p.1", "loc", "https://kbcard.com")));
        when(kureRuntime.query(org.mockito.ArgumentMatchers.any()))
                .thenThrow(new KureRuntimeException("runtime unavailable"));
        when(chunk.getId()).thenReturn(chunkId);
        when(keywordSearch.searchApproved(anyString(), anyInt())).thenReturn(List.of(chunk));

        OfficialSearchResponse response = service.search(new OfficialSearchRequest(
                "분실 안내", "CARD", "KB국민카드", null, null, List.of(), 10));

        assertThat(response.status()).isEqualTo(RetrievalStatus.FOUND);
        assertThat(response.degraded()).isTrue();
        assertThat(response.candidates()).hasSize(1);
        assertThat(response.coverageGaps()).containsExactly("SEMANTIC_BRANCH_UNAVAILABLE");
    }

    @Test
    void failed_semantic_branch_and_empty_keyword_branch_is_unavailable_not_no_match() {
        UUID generationId = UUID.randomUUID();
        RetrievalGeneration generation = mock(RetrievalGeneration.class);
        when(generation.getId()).thenReturn(generationId);
        when(generation.getStatus()).thenReturn(RetrievalGenerationStatus.READY);
        when(activeGeneration.current()).thenReturn(Optional.of(generation));
        UUID chunkId = UUID.randomUUID();
        when(corpusSnapshot.readyChunks(generationId)).thenReturn(List.of(
                new RetrievalCorpusSnapshotService.EligibleChunk(
                        chunkId, "예금 보호", UUID.randomUUID(), 1,
                        LocalDate.of(2025, 9, 1), null, "{}", "금융위원회",
                        "예금보호 Q&A", "예금", null, "p.2", "locator", "https://www.fsc.go.kr")));
        when(kureRuntime.query(org.mockito.ArgumentMatchers.any()))
                .thenThrow(new KureRuntimeException("generation artifact unavailable"));
        when(keywordSearch.searchApproved(anyString(), anyInt())).thenReturn(List.of());

        OfficialSearchResponse response = service.searchReviewedCandidates(new OfficialSearchRequest(
                "예금 보호 한도", "DEPOSITS_ACCOUNTS", null, null, null, List.of(), 10, null),
                java.util.Set.of(chunkId));

        assertThat(response.status()).isEqualTo(RetrievalStatus.TEMPORARILY_UNAVAILABLE);
        assertThat(response.candidates()).isEmpty();
        assertThat(response.coverageGaps()).containsExactly("SEMANTIC_BRANCH_UNAVAILABLE");
    }

    @Test
    void incident_date_excludes_future_and_unknown_applicability_without_guessing() {
        UUID generationId = UUID.randomUUID();
        RetrievalGeneration generation = mock(RetrievalGeneration.class);
        when(generation.getId()).thenReturn(generationId);
        when(generation.getStatus()).thenReturn(RetrievalGenerationStatus.READY);
        when(activeGeneration.current()).thenReturn(Optional.of(generation));
        when(corpusSnapshot.readyChunks(generationId)).thenReturn(List.of(
                new RetrievalCorpusSnapshotService.EligibleChunk(
                        UUID.randomUUID(), "future", UUID.randomUUID(), 2,
                        LocalDate.of(2027, 1, 1), null,
                        "{}", "KB국민카드", "약관", "분실", "제1조", "p.1", "loc", "url"),
                new RetrievalCorpusSnapshotService.EligibleChunk(
                        UUID.randomUUID(), "unknown", UUID.randomUUID(), 1,
                        null, null,
                        "{}", "KB국민카드", "약관", "분실", "제1조", "p.1", "loc", "url")));

        OfficialSearchResponse response = service.search(new OfficialSearchRequest(
                "분실", "CARD", "KB국민카드", null,
                LocalDate.of(2026, 1, 1), List.of(), 10));

        assertThat(response.status()).isEqualTo(RetrievalStatus.NO_MATCH);
        assertThat(response.coverageGaps()).containsExactly("TEMPORAL_APPLICABILITY_UNKNOWN");
    }

    @Test
    void incident_date_keeps_only_the_applicable_version() {
        UUID generationId = UUID.randomUUID();
        UUID applicableId = UUID.randomUUID();
        RetrievalGeneration generation = mock(RetrievalGeneration.class);
        when(generation.getId()).thenReturn(generationId);
        when(generation.getStatus()).thenReturn(RetrievalGenerationStatus.READY);
        when(activeGeneration.current()).thenReturn(Optional.of(generation));
        when(corpusSnapshot.readyChunks(generationId)).thenReturn(List.of(
                new RetrievalCorpusSnapshotService.EligibleChunk(
                        applicableId, "적용 가능한 분실 조항", UUID.randomUUID(), 1,
                        LocalDate.of(2025, 1, 1), LocalDate.of(2026, 12, 31),
                        "{}", "KB국민카드", "약관", "분실", "제40조", "p.29", "loc", "url"),
                new RetrievalCorpusSnapshotService.EligibleChunk(
                        UUID.randomUUID(), "미래 버전", UUID.randomUUID(), 2,
                        LocalDate.of(2027, 1, 1), null,
                        "{}", "KB국민카드", "약관", "분실", "제40조", "p.29", "loc", "url")));
        when(kureRuntime.query(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new KureRuntimeClient.KureRuntimeQueryResult(
                        generationId,
                        List.of(new KureRuntimeClient.KureRuntimeQueryResult.Hit(
                                applicableId, 1, 1.0, generationId))));
        when(keywordSearch.searchApproved(anyString(), anyInt())).thenReturn(List.of());

        OfficialSearchResponse response = service.search(new OfficialSearchRequest(
                "분실", "CARD", "KB국민카드", null,
                LocalDate.of(2026, 1, 1), List.of(), 10));

        assertThat(response.status()).isEqualTo(RetrievalStatus.FOUND);
        assertThat(response.candidates()).extracting(OfficialEvidenceCandidate::sourceChunkId)
                .containsExactly(applicableId);
        assertThat(response.coverageGaps()).isEmpty();
    }

    @Test
    void institution_scope_does_not_match_another_institution_mentioned_in_body() {
        UUID generationId = UUID.randomUUID();
        RetrievalGeneration generation = mock(RetrievalGeneration.class);
        when(generation.getId()).thenReturn(generationId);
        when(generation.getStatus()).thenReturn(RetrievalGenerationStatus.READY);
        when(activeGeneration.current()).thenReturn(Optional.of(generation));
        when(corpusSnapshot.readyChunks(generationId)).thenReturn(List.of(
                new RetrievalCorpusSnapshotService.EligibleChunk(
                        UUID.randomUUID(), "신한카드와 KB국민카드의 교환 정보", UUID.randomUUID(), 1,
                        LocalDate.of(2025, 1, 1), null,
                        "{}", "㈜KB국민카드", "약관", "분실", "제40조", "p.29", "loc", "url")));

        OfficialSearchResponse response = service.search(new OfficialSearchRequest(
                "신한카드 분실", "CARD", "신한카드", "신용카드", null, List.of(), 10));

        assertThat(response.status()).isEqualTo(RetrievalStatus.NO_MATCH);
        assertThat(response.coverageGaps()).containsExactly("NO_APPROVED_READY_CORPUS_FOR_SCOPE");
    }

    @Test
    void card_scope_rejects_explicitly_out_of_scope_product_or_incident_terms() {
        RetrievalGeneration generation = mock(RetrievalGeneration.class);
        when(generation.getStatus()).thenReturn(RetrievalGenerationStatus.READY);
        when(activeGeneration.current()).thenReturn(Optional.of(generation));

        OfficialSearchResponse response = service.search(new OfficialSearchRequest(
                "해외 카드 부정사용", "CARD", "KB국민카드", "신용카드", null, List.of(), 10));

        assertThat(response.status()).isEqualTo(RetrievalStatus.NO_MATCH);
        assertThat(response.coverageGaps()).containsExactly("CARD_SCOPE_OUT_OF_SCOPE");
    }

    @Test
    void breadth_scenario_scope_excludes_card_chunks_from_hybrid_candidates() {
        UUID generationId = UUID.randomUUID();
        UUID breadthChunkId = UUID.randomUUID();
        UUID cardChunkId = UUID.randomUUID();
        RetrievalGeneration generation = mock(RetrievalGeneration.class);
        when(generation.getId()).thenReturn(generationId);
        when(generation.getStatus()).thenReturn(RetrievalGenerationStatus.READY);
        when(activeGeneration.current()).thenReturn(Optional.of(generation));
        when(corpusSnapshot.readyChunks(generationId)).thenReturn(List.of(
                new RetrievalCorpusSnapshotService.EligibleChunk(
                        breadthChunkId, "의심 송금 신고", UUID.randomUUID(), 1,
                        LocalDate.of(2026, 2, 12), null, "{}", "금융위원회",
                        "피싱 예방 안내", "지급정지", null, null, "p1", "https://fsc.go.kr",
                        "fsc-2026-alert"),
                new RetrievalCorpusSnapshotService.EligibleChunk(
                        cardChunkId, "카드 분실 안내", UUID.randomUUID(), 1,
                        LocalDate.of(2025, 1, 1), null, "{}", "㈜KB국민카드",
                        "카드 약관", "분실", null, null, "p1", "https://kbcard.com",
                        "kb-personal-card-terms-260402")));
        when(kureRuntime.query(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new KureRuntimeClient.KureRuntimeQueryResult(
                        generationId,
                        List.of(new KureRuntimeClient.KureRuntimeQueryResult.Hit(
                                breadthChunkId, 1, 1.0, generationId))));
        when(keywordSearch.searchApproved(anyString(), anyInt())).thenReturn(List.of());

        OfficialSearchResponse response = service.search(new OfficialSearchRequest(
                "의심 송금", "FINANCIAL_FRAUD", "금융위원회", null, null, List.of(), 10,
                "VOICE_PHISHING_SUSPICIOUS_TRANSFER"));

        assertThat(response.status()).isEqualTo(RetrievalStatus.FOUND);
        assertThat(response.candidates()).extracting(OfficialEvidenceCandidate::sourceChunkId)
                .containsExactly(breadthChunkId)
                .doesNotContain(cardChunkId);
    }

    @Test
    void passage_expansion_keeps_parent_article_and_exception_chunks_in_one_version() {
        when(corpusSnapshot.mayExpand(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anySet())).thenReturn(true);
        UUID generationId = UUID.randomUUID();
        UUID documentId = UUID.randomUUID();
        UUID candidateChunkId = UUID.randomUUID();
        UUID referencedChunkId = UUID.randomUUID();
        RetrievalGeneration generation = mock(RetrievalGeneration.class);
        when(generation.getId()).thenReturn(generationId);
        when(generation.getStatus()).thenReturn(RetrievalGenerationStatus.READY);
        when(activeGeneration.current()).thenReturn(Optional.of(generation));
        when(corpusSnapshot.readyChunks(generationId)).thenReturn(List.of(
                new RetrievalCorpusSnapshotService.EligibleChunk(
                        candidateChunkId, "분실 조항 본문", documentId, 1,
                        LocalDate.of(2025, 1, 1), null,
                        "{\"referencedChunkIds\":[\"" + referencedChunkId + "\"]}",
                        "KB국민카드", "약관", "분실", "제40조", "p.29", "loc", "url")));
        when(kureRuntime.query(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new KureRuntimeClient.KureRuntimeQueryResult(
                        generationId,
                        List.of(new KureRuntimeClient.KureRuntimeQueryResult.Hit(
                                candidateChunkId, 1, 3.0, generationId))));
        when(keywordSearch.searchApproved(anyString(), anyInt())).thenReturn(List.of());

        SourceDocument document = mock(SourceDocument.class);
        when(document.getStatus()).thenReturn(SourceDocumentStatus.ACTIVE);
        SourceChunk candidate = mock(SourceChunk.class);
        SourceChunk parent = mock(SourceChunk.class);
        SourceChunk exception = mock(SourceChunk.class);
        SourceChunk unrelated = mock(SourceChunk.class);
        SourceChunk referenced = mock(SourceChunk.class);
        when(candidate.getId()).thenReturn(candidateChunkId);
        when(candidate.getBody()).thenReturn("분실 조항 본문");
        when(candidate.getSequence()).thenReturn(2);
        when(candidate.getSourceDocument()).thenReturn(document);
        when(parent.getId()).thenReturn(UUID.randomUUID());
        when(parent.getBody()).thenReturn("제40조의 부모 내용");
        when(parent.getSequence()).thenReturn(1);
        when(parent.getArticleReference()).thenReturn("제40조");
        when(parent.getParentSection()).thenReturn("분실");
        when(parent.getSourceDocument()).thenReturn(document);
        when(exception.getId()).thenReturn(UUID.randomUUID());
        when(exception.getBody()).thenReturn("다만 예외가 적용된다");
        when(exception.getSequence()).thenReturn(3);
        when(exception.getArticleReference()).thenReturn("제40조");
        when(exception.getParentSection()).thenReturn("분실");
        when(exception.getSourceDocument()).thenReturn(document);
        when(unrelated.getId()).thenReturn(UUID.randomUUID());
        when(unrelated.getBody()).thenReturn("다른 조항");
        when(unrelated.getArticleReference()).thenReturn("제41조");
        when(unrelated.getParentSection()).thenReturn("분실");
        when(unrelated.getSourceDocument()).thenReturn(document);
        when(referenced.getId()).thenReturn(referencedChunkId);
        when(referenced.getBody()).thenReturn("참조된 제41조 내용");
        when(referenced.getSequence()).thenReturn(5);
        when(referenced.getArticleReference()).thenReturn("제41조");
        when(referenced.getParentSection()).thenReturn("참조");
        when(referenced.getSourceDocument()).thenReturn(document);
        for (SourceChunk chunk : List.of(candidate, parent, exception, unrelated, referenced)) {
            when(chunk.getReviewStatus()).thenReturn(SourceChunkReviewStatus.APPROVED);
        }
        when(sourceChunkRepository.findAllBySourceDocument_IdOrderBySequenceAsc(documentId))
                .thenReturn(List.of(candidate, parent, exception, unrelated, referenced));

        OfficialSearchResponse response = service.search(new OfficialSearchRequest(
                "분실", "CARD", "KB국민카드", null, null, List.of(), 10));
        List<SourcePassage> passages = service.getPassages(
                response.searchId(), List.of(response.candidates().getFirst().candidateId()));

        assertThat(passages).hasSize(1);
        assertThat(passages.getFirst().sourceChunkIds())
                .containsExactly(parent.getId(), candidateChunkId, exception.getId(), referencedChunkId);
        assertThat(passages.getFirst().text())
                .contains("제40조의 부모 내용", "분실 조항 본문", "다만 예외가 적용된다", "참조된 제41조 내용")
                .doesNotContain("다른 조항");
    }
}
