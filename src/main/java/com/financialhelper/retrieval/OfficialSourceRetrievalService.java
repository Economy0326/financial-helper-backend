package com.financialhelper.retrieval;

import com.financialhelper.source.ActiveRetrievalGenerationPersistenceService;
import com.financialhelper.source.RetrievalGeneration;
import com.financialhelper.source.RetrievalGenerationStatus;
import com.financialhelper.source.SourceChunk;

import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 두 retrieval branch를 조정하고 검색 범위 candidate 경계를 담당한다.
 * 금융 조언이나 Procedure 대신 의도적으로 candidate를 반환한다.
 */
@Service
public class OfficialSourceRetrievalService {

    private static final Logger log = LoggerFactory.getLogger(OfficialSourceRetrievalService.class);

    private final ActiveRetrievalGenerationPersistenceService activeGeneration;
    private final RetrievalCorpusSnapshotService corpusSnapshot;
    private final SourceKeywordSearchService keywordSearch;
    private final KureRuntimeClient kureRuntime;

    public OfficialSourceRetrievalService(
            ActiveRetrievalGenerationPersistenceService activeGeneration,
            RetrievalCorpusSnapshotService corpusSnapshot,
            SourceKeywordSearchService keywordSearch,
            KureRuntimeClient kureRuntime
    ) {
        this.activeGeneration = activeGeneration;
        this.corpusSnapshot = corpusSnapshot;
        this.keywordSearch = keywordSearch;
        this.kureRuntime = kureRuntime;
    }

    public OfficialSearchResponse searchCandidates(OfficialSearchRequest request) {
        return searchInternal(request, null);
    }

    public OfficialSearchResponse searchReviewedCandidates(OfficialSearchRequest request,
                                                            Set<UUID> reviewedChunkIds) {
        if (reviewedChunkIds == null) throw new IllegalArgumentException("reviewed chunks required");
        return searchInternal(request, reviewedChunkIds);
    }

    private OfficialSearchResponse searchInternal(OfficialSearchRequest request, Set<UUID> reviewedChunkIds) {
        if (request == null) {
            throw new IllegalArgumentException("request must not be null");
        }
        if (request.institution() == null && reviewedChunkIds == null) {
            return new OfficialSearchResponse(
                    RetrievalStatus.NEEDS_CLARIFICATION, false,
                    List.of("INSTITUTION"), List.of(), List.of());
        }

        RetrievalGeneration generation = activeGeneration.current().orElse(null);
        if (generation == null || generation.getStatus() != RetrievalGenerationStatus.READY) {
            return new OfficialSearchResponse(
                    RetrievalStatus.NO_MATCH, false, List.of(),
                    List.of("NO_ACTIVE_READY_GENERATION"), List.of());
        }

        if (isOutOfScopeCardRequest(request)) {
            return new OfficialSearchResponse(
                    RetrievalStatus.NO_MATCH, false, List.of(),
                    List.of("CARD_SCOPE_OUT_OF_SCOPE"), List.of());
        }

        if (request.scenario() != null && !isSupportedScenario(request.scenario())) {
            return new OfficialSearchResponse(
                    RetrievalStatus.NO_MATCH, false, List.of(),
                    List.of("UNSUPPORTED_SCENARIO"), List.of());
        }

        List<RetrievalCorpusSnapshotService.EligibleChunk> scopedCorpus = corpusSnapshot
                .readyChunks(generation.getId()).stream()
                .filter(chunk -> reviewedChunkIds == null
                        ? matchesNonTemporalScope(chunk, request)
                        : reviewedChunkIds.contains(chunk.sourceChunkId()))
                .toList();
        boolean temporalUnknown = request.incidentDate() != null
                && scopedCorpus.stream().anyMatch(chunk ->
                chunk.applicabilityStartDate() == null);
        List<RetrievalCorpusSnapshotService.EligibleChunk> corpus = scopedCorpus.stream()
                .filter(chunk -> isTemporallyApplicable(chunk, request.incidentDate()))
                .toList();
        if (corpus.isEmpty()) {
            List<String> gaps = temporalUnknown
                    ? List.of("TEMPORAL_APPLICABILITY_UNKNOWN")
                    : List.of("NO_APPROVED_READY_CORPUS_FOR_SCOPE");
            return new OfficialSearchResponse(
                    RetrievalStatus.NO_MATCH, false, List.of(),
                    gaps, List.of());
        }

        Map<UUID, RetrievalCorpusSnapshotService.EligibleChunk> eligible = new HashMap<>();
        corpus.forEach(chunk -> eligible.put(chunk.sourceChunkId(), chunk));
        List<ReciprocalRankFusion.RankedHit> semantic = List.of();
        List<ReciprocalRankFusion.RankedHit> keyword = List.of();
        boolean semanticFailed = false;
        boolean keywordFailed = false;

        try {
            KureRuntimeClient.KureRuntimeQueryResult result = kureRuntime.query(
                    new KureRuntimeClient.KureRuntimeQueryRequest(
                            generation.getId(), request.query().isBlank()
                                    ? request.institution() : request.query(),
                            Math.min(100, request.limit()),
                            eligible.keySet()));
            if (!generation.getId().equals(result.generationId())) {
                throw new KureRuntimeException("KURE query generation mismatch");
            }
            List<ReciprocalRankFusion.RankedHit> semanticHits = new ArrayList<>();
            for (KureRuntimeClient.KureRuntimeQueryResult.Hit hit : result.results()) {
                if (!generation.getId().equals(hit.generationId())
                        || !eligible.containsKey(hit.sourceChunkId())) {
                    throw new KureRuntimeException("KURE returned an ineligible source chunk");
                }
                semanticHits.add(new ReciprocalRankFusion.RankedHit(
                        hit.sourceChunkId(), hit.rank(), hit.maxSimScore(),
                        ReciprocalRankFusion.Branch.SEMANTIC));
            }
            semantic = List.copyOf(semanticHits);
        } catch (RuntimeException exception) {
            semanticFailed = true;
            log.warn("Official retrieval semantic branch unavailable. category={}, type={}",
                    semanticFailureCategory(exception), exception.getClass().getSimpleName());
        }

        try {
            String keywordQuery = request.query().isBlank() ? request.institution() : request.query();
            List<SourceChunk> keywordChunks = keywordSearch.searchApproved(
                    keywordQuery,
                    // keyword repository는 의도적으로 generation에 독립적이다. immutable한
                    // generation 범위 eligibility set을 적용하기 전에 제한된 최댓값을 조회한다.
                    // 그렇지 않으면 오래된 chunk version이 caller의 작은 limit을 소비해
                    // 모든 eligible chunk를 가릴 수 있다.
                    100);
            List<ReciprocalRankFusion.RankedHit> keywordHits = new ArrayList<>();
            int rank = 0;
            for (SourceChunk chunk : keywordChunks) {
                if (eligible.containsKey(chunk.getId())) {
                    rank++;
                    keywordHits.add(new ReciprocalRankFusion.RankedHit(
                            chunk.getId(), rank, 0.0,
                            ReciprocalRankFusion.Branch.KEYWORD));
                }
            }
            keyword = List.copyOf(keywordHits);
        } catch (RuntimeException exception) {
            keywordFailed = true;
            log.warn("Official retrieval keyword branch unavailable. category=KEYWORD_RETRIEVAL_FAILED, type={}",
                    exception.getClass().getSimpleName());
        }

        List<ReciprocalRankFusion.FusedHit> fused = ReciprocalRankFusion.fuse(
                semantic, keyword, request.limit());
        boolean degraded = semanticFailed || keywordFailed;
        RetrievalStatus status;
        List<String> gaps = new ArrayList<>();
        if (temporalUnknown) {
            gaps.add("TEMPORAL_APPLICABILITY_UNKNOWN");
        }
        if (semanticFailed) {
            gaps.add("SEMANTIC_BRANCH_UNAVAILABLE");
        }
        if (keywordFailed) {
            gaps.add("KEYWORD_BRANCH_UNAVAILABLE");
        }
        // An empty surviving branch cannot prove absence while the other branch failed.
        if (fused.isEmpty() && (semanticFailed || keywordFailed)) {
            status = RetrievalStatus.TEMPORARILY_UNAVAILABLE;
        } else if (fused.isEmpty()) {
            status = RetrievalStatus.NO_MATCH;
            if (gaps.isEmpty()) {
                gaps.add("NO_MATCHING_APPROVED_EVIDENCE");
            }
        } else {
            status = RetrievalStatus.FOUND;
        }

        List<OfficialEvidenceCandidate> candidates = new ArrayList<>();
        UUID finalGeneration = activeGeneration.currentId().orElseThrow(UnknownRetrievalCandidateException::new);
        if (!generation.getId().equals(finalGeneration)) {
            throw new UnknownRetrievalCandidateException();
        }
        Set<UUID> returnedIds = fused.stream().map(ReciprocalRankFusion.FusedHit::sourceChunkId).collect(java.util.stream.Collectors.toSet());
        Set<UUID> stillEligible = fused.isEmpty() ? Set.of() : corpusSnapshot.readyChunks(generation.getId(), returnedIds).stream()
                .map(RetrievalCorpusSnapshotService.EligibleChunk::sourceChunkId).collect(java.util.stream.Collectors.toSet());
        int rank = 1;
        for (ReciprocalRankFusion.FusedHit hit : fused) {
            if (!stillEligible.contains(hit.sourceChunkId())) {
                continue;
            }
            RetrievalCorpusSnapshotService.EligibleChunk chunk = eligible.get(hit.sourceChunkId());
            OfficialEvidenceCandidate candidate = new OfficialEvidenceCandidate(
                    chunk.sourceChunkId(), chunk.sourceDocumentId(), generation.getId(),
                    rank++, hit.semanticScore() == 0.0 ? null : hit.semanticScore(),
                    hit.keywordScore() == 0.0 ? null : hit.keywordScore(), hit.rrfScore(),
                    chunk.organizationName(), chunk.title(), chunk.documentVersion(),
                    chunk.parentSection(),
                    chunk.representationMetadataJson(),
                    chunk.articleReference(), chunk.pageReference(), chunk.locator(),
                    chunk.canonicalUrl(), chunk.body(), chunk.publishedAt(),
                    chunk.documentClaim() ? "NOT_VERIFIED" : null);
            candidates.add(candidate);
        }
        if (candidates.isEmpty() && status == RetrievalStatus.FOUND) {
            status = degraded ? RetrievalStatus.TEMPORARILY_UNAVAILABLE : RetrievalStatus.NO_MATCH;
            gaps.add("EVIDENCE_NO_LONGER_AVAILABLE");
        }
        if (!candidates.isEmpty()) {
            Set<UUID> beforeReturn = corpusSnapshot.readyChunks(generation.getId(), candidates.stream().map(OfficialEvidenceCandidate::sourceChunkId).collect(java.util.stream.Collectors.toSet())).stream()
                    .map(RetrievalCorpusSnapshotService.EligibleChunk::sourceChunkId).collect(java.util.stream.Collectors.toSet());
            if (!beforeReturn.containsAll(candidates.stream().map(OfficialEvidenceCandidate::sourceChunkId).toList())) {

                throw new UnknownRetrievalCandidateException();
            }
            if (!generation.getId().equals(activeGeneration.currentId().orElse(null))) {
                throw new UnknownRetrievalCandidateException();
            }
        }
        return new OfficialSearchResponse(status, degraded, List.of(), gaps, candidates);
    }

    private boolean matchesNonTemporalScope(
            RetrievalCorpusSnapshotService.EligibleChunk chunk,
            OfficialSearchRequest request
    ) {
        String institution = normalize(request.institution());
        String organization = normalize(chunk.organizationName());
        boolean commonSource = contains(organization, "여신금융협회")
                || contains(organization, "금융위원회")
                || contains(organization, "금융감독원");
        if (request.scenario() != null && !matchesScenarioSource(chunk, request.scenario())) {
            return false;
        }
        if (institution != null && !commonSource
                && !contains(organization, institution)
        ) {
            return false;
        }
        boolean cardScope = request.scenario() == null
                ? request.category() == null || "CARD".equalsIgnoreCase(request.category())
                : "CARD_LOSS_UNAUTHORIZED_USE".equalsIgnoreCase(request.scenario());
        if (cardScope && request.productType() != null) {
            String product = normalize(request.productType());
            if (containsAny(product, CARD_OUT_OF_SCOPE_TERMS)
                    || !contains(product, "신용카드")) {
                return false;
            }
        }
        if (request.category() != null && !"CARD".equalsIgnoreCase(request.category())
                && request.scenario() == null) {
            return false;
        }
        return true;
    }

    private String semanticFailureCategory(RuntimeException exception) {
        String message = exception.getMessage() == null ? "" : exception.getMessage().toLowerCase(java.util.Locale.ROOT);
        return message.contains("generation") || message.contains("ineligible")
                ? "RETRIEVAL_GENERATION_MISMATCH"
                : "RETRIEVAL_QUERY_FAILED";
    }

    private boolean isSupportedScenario(String scenario) {
        return Set.of("CARD_LOSS_UNAUTHORIZED_USE", "VOICE_PHISHING_SUSPICIOUS_TRANSFER",
                "UNAUTHORIZED_ACCOUNT_TRANSFER", "PERSONAL_INFO_SMISHING_MALICIOUS_APP")
                .contains(scenario.toUpperCase(java.util.Locale.ROOT));
    }

    private boolean matchesScenarioSource(RetrievalCorpusSnapshotService.EligibleChunk chunk,
                                          String scenario) {
        if ("CARD_LOSS_UNAUTHORIZED_USE".equalsIgnoreCase(scenario)) {
            return true;
        }
        if (chunk.sourceKey() != null) {
            return switch (scenario.toUpperCase(java.util.Locale.ROOT)) {
                case "VOICE_PHISHING_SUSPICIOUS_TRANSFER" ->
                        Set.of("fsc-2026-alert", "police-campaign", "police-reporting",
                                "police-response").contains(chunk.sourceKey());
                case "UNAUTHORIZED_ACCOUNT_TRANSFER" ->
                        Set.of("fsc-2026-alert", "police-reporting",
                                "police-response").contains(chunk.sourceKey());
                case "PERSONAL_INFO_SMISHING_MALICIOUS_APP" ->
                        Set.of("fsc-2026-alert", "fsc-personal-info", "kisa-118",
                                "police-reporting").contains(chunk.sourceKey());
                default -> false;
            };
        }
        String key = (chunk.title() == null ? "" : chunk.title()) + " "
                + (chunk.canonicalUrl() == null ? "" : chunk.canonicalUrl());
        String value = key.toLowerCase(java.util.Locale.ROOT);
        return switch (scenario.toUpperCase(java.util.Locale.ROOT)) {
            case "VOICE_PHISHING_SUSPICIOUS_TRANSFER" -> value.contains("피싱")
                    || value.contains("counterscam112") || value.contains("지급정지");
            case "UNAUTHORIZED_ACCOUNT_TRANSFER" -> value.contains("전자금융")
                    || value.contains("계좌") || value.contains("이체");
            case "PERSONAL_INFO_SMISHING_MALICIOUS_APP" -> value.contains("kisa")
                    || value.contains("스미싱") || value.contains("개인정보");
            default -> false;
        };
    }

    private boolean isOutOfScopeCardRequest(OfficialSearchRequest request) {
        if (request == null) {
            return false;
        }
        boolean cardScope = request.scenario() == null
                ? request.category() == null || "CARD".equalsIgnoreCase(request.category())
                : "CARD_LOSS_UNAUTHORIZED_USE".equalsIgnoreCase(request.scenario());
        if (!cardScope) return false;
        return containsAny(normalize(request.query()), CARD_OUT_OF_SCOPE_TERMS)
                || (request.productType() != null
                && (containsAny(normalize(request.productType()), CARD_OUT_OF_SCOPE_TERMS)
                || !contains(normalize(request.productType()), "신용카드")));
    }

    private static final List<String> CARD_OUT_OF_SCOPE_TERMS = List.of(
            "체크카드", "선불카드", "법인카드", "가족카드", "kb비씨", "비씨카드",
            "카드론", "현금서비스", "해외", "계좌이체", "송금", "보이스피싱"
    );

    private boolean isTemporallyApplicable(
            RetrievalCorpusSnapshotService.EligibleChunk chunk,
            java.time.LocalDate incidentDate
    ) {
        if (incidentDate == null) {
            return true;
        }
        if (chunk.applicabilityStartDate() == null) {
            return false;
        }
        return !incidentDate.isBefore(chunk.applicabilityStartDate())
                && (chunk.applicabilityEndDate() == null
                || !incidentDate.isAfter(chunk.applicabilityEndDate()));
    }

    private static String normalize(String value) {
        return value == null ? "" : value.toLowerCase().replaceAll("\\s+", "");
    }

    private static boolean contains(String value, String needle) {
        return needle != null && !needle.isBlank() && value.contains(needle);
    }

    private static boolean containsAny(String value, List<String> needles) {
        return needles.stream().anyMatch(needle -> contains(value, needle));
    }
}
