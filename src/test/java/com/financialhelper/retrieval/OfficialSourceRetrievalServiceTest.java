package com.financialhelper.retrieval;

import com.financialhelper.source.ActiveRetrievalGenerationPersistenceService;
import com.financialhelper.source.RetrievalGeneration;
import com.financialhelper.source.RetrievalGenerationStatus;
import com.financialhelper.source.SourceChunk;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.time.LocalDate;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doReturn;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;

@ExtendWith(MockitoExtension.class)
class OfficialSourceRetrievalServiceTest {
    @Mock private ActiveRetrievalGenerationPersistenceService activeGeneration;
    @Mock private RetrievalCorpusSnapshotService corpusSnapshot;
    @Mock private SourceKeywordSearchService keywordSearch;
    @Mock private KureRuntimeClient kureRuntime;

    private OfficialSourceRetrievalService service;

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.lenient().when(activeGeneration.currentId()).thenAnswer(invocation ->
                activeGeneration.current().map(RetrievalGeneration::getId));
        org.mockito.Mockito.lenient().when(corpusSnapshot.readyChunks(org.mockito.ArgumentMatchers.any(UUID.class), org.mockito.ArgumentMatchers.anySet()))
                .thenAnswer(invocation -> {
                    Set<UUID> ids = invocation.getArgument(1);
                    return corpusSnapshot.readyChunks(invocation.getArgument(0, UUID.class)).stream()
                            .filter(chunk -> ids.contains(chunk.sourceChunkId())).toList();
                });
        service = new OfficialSourceRetrievalService(
                activeGeneration, corpusSnapshot, keywordSearch,
                kureRuntime);
    }

    @Test
    void missing_institution_is_a_clarification_not_a_corpus_gap() {
        OfficialSearchResponse response = service.searchCandidates(new OfficialSearchRequest(
                "분실 카드", "CARD", null, "신용카드", null, List.of(), 10));

        assertThat(response.status()).isEqualTo(RetrievalStatus.NEEDS_CLARIFICATION);
        assertThat(response.missingFacts()).containsExactly("INSTITUTION");
        assertThat(response.coverageGaps()).isEmpty();
    }

    @Test
    void no_active_generation_is_reported_as_a_coverage_gap() {
        when(activeGeneration.current()).thenReturn(Optional.empty());

        OfficialSearchResponse response = service.searchCandidates(new OfficialSearchRequest(
                "분실 카드", "CARD", "KB국민카드", "신용카드", null, List.of(), 10));

        assertThat(response.status()).isEqualTo(RetrievalStatus.NO_MATCH);
        assertThat(response.coverageGaps()).containsExactly("NO_ACTIVE_READY_GENERATION");
    }

    @Test
    void one_branch_failure_returns_available_evidence_as_degraded() {
        UUID generationId = UUID.randomUUID();
        UUID chunkId = UUID.randomUUID();
        stubAvailableKeywordCandidate(generationId, chunkId);

        OfficialSearchResponse response = service.searchCandidates(new OfficialSearchRequest(
                "분실 안내", "CARD", "KB국민카드", null, null, List.of(), 10));

        assertThat(response.status()).isEqualTo(RetrievalStatus.FOUND);
        assertThat(response.degraded()).isTrue();
        assertThat(response.candidates()).hasSize(1);
        assertThat(response.coverageGaps()).containsExactly("SEMANTIC_BRANCH_UNAVAILABLE");
    }

    @Test
    void finalGenerationSwitchBlocksCandidateReturn() {
        UUID generationId = UUID.randomUUID();
        stubAvailableKeywordCandidate(generationId, UUID.randomUUID());
        doReturn(Optional.of(generationId), Optional.of(UUID.randomUUID()))
                .when(activeGeneration).currentId();

        assertThatThrownBy(() -> service.searchCandidates(new OfficialSearchRequest(
                "분실 안내", "CARD", "KB국민카드", null, null, List.of(), 10)))
                .isInstanceOf(UnknownRetrievalCandidateException.class);
    }

    @Test
    void finalEligibilityWithdrawalBlocksCandidateReturn() {
        UUID generationId = UUID.randomUUID();
        UUID chunkId = UUID.randomUUID();
        stubAvailableKeywordCandidate(generationId, chunkId);
        doReturn(corpusSnapshot.readyChunks(generationId), List.of())
                .when(corpusSnapshot).readyChunks(generationId, Set.of(chunkId));

        assertThatThrownBy(() -> service.searchCandidates(new OfficialSearchRequest(
                "분실 안내", "CARD", "KB국민카드", null, null, List.of(), 10)))
                .isInstanceOf(UnknownRetrievalCandidateException.class);
    }

    private void stubAvailableKeywordCandidate(UUID generationId, UUID chunkId) {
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
                Set.of(chunkId));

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

        OfficialSearchResponse response = service.searchCandidates(new OfficialSearchRequest(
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

        OfficialSearchResponse response = service.searchCandidates(new OfficialSearchRequest(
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

        OfficialSearchResponse response = service.searchCandidates(new OfficialSearchRequest(
                "신한카드 분실", "CARD", "신한카드", "신용카드", null, List.of(), 10));

        assertThat(response.status()).isEqualTo(RetrievalStatus.NO_MATCH);
        assertThat(response.coverageGaps()).containsExactly("NO_APPROVED_READY_CORPUS_FOR_SCOPE");
    }

    @Test
    void card_scope_rejects_explicitly_out_of_scope_product_or_incident_terms() {
        RetrievalGeneration generation = mock(RetrievalGeneration.class);
        when(generation.getStatus()).thenReturn(RetrievalGenerationStatus.READY);
        when(activeGeneration.current()).thenReturn(Optional.of(generation));

        OfficialSearchResponse response = service.searchCandidates(new OfficialSearchRequest(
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

        OfficialSearchResponse response = service.searchCandidates(new OfficialSearchRequest(
                "의심 송금", "FINANCIAL_FRAUD", "금융위원회", null, null, List.of(), 10,
                "VOICE_PHISHING_SUSPICIOUS_TRANSFER"));

        assertThat(response.status()).isEqualTo(RetrievalStatus.FOUND);
        assertThat(response.candidates()).extracting(OfficialEvidenceCandidate::sourceChunkId)
                .containsExactly(breadthChunkId)
                .doesNotContain(cardChunkId);
    }
}
