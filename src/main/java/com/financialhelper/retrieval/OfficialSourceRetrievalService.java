package com.financialhelper.retrieval;

import com.financialhelper.source.ActiveRetrievalGenerationPersistenceService;
import com.financialhelper.source.RetrievalGeneration;
import com.financialhelper.source.RetrievalGenerationStatus;
import com.financialhelper.source.SourceChunk;
import com.financialhelper.source.SourceChunkRepository;
import com.financialhelper.source.SourceChunkReviewStatus;
import com.financialhelper.source.SourceDocumentStatus;
import com.financialhelper.source.RetrievalGenerationRepository;
import com.financialhelper.account.Account;
import com.financialhelper.account.AccountSessionService;
import com.financialhelper.consultation.Consultation;
import com.financialhelper.consultation.ConsultationRepository;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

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
    private final SourceChunkRepository sourceChunkRepository;
    private final Map<UUID, SearchContext> legacyContexts = new ConcurrentHashMap<>();
    private final PersistentSearchContextRepository persistentContextRepository;
    private final ConsultationRepository consultationRepository;
    private final AccountSessionService accountSessionService;
    private final RetrievalGenerationRepository retrievalGenerationRepository;
    private final JsonMapper jsonMapper;
    private final java.time.Duration contextTtl;

    public OfficialSourceRetrievalService(
            ActiveRetrievalGenerationPersistenceService activeGeneration,
            RetrievalCorpusSnapshotService corpusSnapshot,
            SourceKeywordSearchService keywordSearch,
            KureRuntimeClient kureRuntime,
            SourceChunkRepository sourceChunkRepository
    ) {
        this(activeGeneration, corpusSnapshot, keywordSearch, kureRuntime,
                sourceChunkRepository, null, null, null, null, null, java.time.Duration.ofMinutes(10));
    }

    @Autowired
    public OfficialSourceRetrievalService(
            ActiveRetrievalGenerationPersistenceService activeGeneration,
            RetrievalCorpusSnapshotService corpusSnapshot,
            SourceKeywordSearchService keywordSearch,
            KureRuntimeClient kureRuntime,
            SourceChunkRepository sourceChunkRepository,
            PersistentSearchContextRepository persistentContextRepository,
            ConsultationRepository consultationRepository,
            AccountSessionService accountSessionService,
            RetrievalGenerationRepository retrievalGenerationRepository,
            JsonMapper jsonMapper,
            @Value("${app.retrieval.search-context-ttl:PT10M}") java.time.Duration contextTtl
    ) {
        this.activeGeneration = activeGeneration;
        this.corpusSnapshot = corpusSnapshot;
        this.keywordSearch = keywordSearch;
        this.kureRuntime = kureRuntime;
        this.sourceChunkRepository = sourceChunkRepository;
        this.persistentContextRepository = persistentContextRepository;
        this.consultationRepository = consultationRepository;
        this.accountSessionService = accountSessionService;
        this.retrievalGenerationRepository = retrievalGenerationRepository;
        this.jsonMapper = jsonMapper;
        this.contextTtl = contextTtl;
    }

    public OfficialSearchResponse retrieve(OfficialSearchRequest request) {
        return search(request);
    }

    public OfficialSearchResponse search(OfficialSearchRequest request) {
        return searchInternal(request, true);
    }

    /** 상담 API에서 사용한다. 현재성 검증 전에는 검색 handle을 저장하지 않는다. */
    public OfficialSearchResponse searchCandidates(OfficialSearchRequest request) {
        return searchInternal(request, false);
    }

    /** Generic document claims only; membership and rights are resolved by the server. */
    public OfficialSearchResponse searchDocumentClaims(String question) {
        return searchDocumentClaims(question, null);
    }

    OfficialSearchResponse searchDocumentClaims(String question, DocumentSearchStages stages) {
        if (question == null || question.isBlank())
            throw new IllegalArgumentException("question is required");
        com.financialhelper.consultation.ConsultationInputPrivacy.requireSafe(question);
        try {
            return searchInternal(new OfficialSearchRequest(question, null, null, null, null, List.of(), 10), false, null, true, stages);
        } catch (UnknownRetrievalCandidateException changed) {
            // A concurrent activation or revocation invalidates the detached result.
            return new OfficialSearchResponse(UUID.randomUUID(), RetrievalStatus.TEMPORARILY_UNAVAILABLE, false,
                    List.of(), List.of("EVIDENCE_CHANGED_DURING_SEARCH"), List.of());
        }
    }

    /** Only the consultation information API uses the explicitly reviewed eligibility set. */
    public OfficialSearchResponse searchReviewedCandidates(OfficialSearchRequest request,
                                                            Set<UUID> reviewedChunkIds) {
        if (reviewedChunkIds == null) throw new IllegalArgumentException("reviewed chunks required");
        return searchInternal(request, false, reviewedChunkIds);
    }

    private OfficialSearchResponse searchInternal(OfficialSearchRequest request, boolean storeContext) {
        return searchInternal(request, storeContext, null);
    }

    private OfficialSearchResponse searchInternal(OfficialSearchRequest request, boolean storeContext,
                                                  Set<UUID> reviewedChunkIds) {
        return searchInternal(request, storeContext, reviewedChunkIds, false, null);
    }

    private OfficialSearchResponse searchInternal(OfficialSearchRequest request, boolean storeContext,
                                                  Set<UUID> reviewedChunkIds, boolean documentClaimMode,
                                                  DocumentSearchStages stages) {
        long timingStart = System.nanoTime();
        if (request == null) {
            throw new IllegalArgumentException("request must not be null");
        }
        UUID searchId = UUID.randomUUID();
        if (!documentClaimMode && request.institution() == null && reviewedChunkIds == null) {
            OfficialSearchResponse response = new OfficialSearchResponse(
                    searchId, RetrievalStatus.NEEDS_CLARIFICATION, false,
                    List.of("INSTITUTION"), List.of(), List.of());
            if (storeContext) remember(searchId, response, Map.of(), null, 0L, 0L);
            return response;
        }

        RetrievalGeneration generation = activeGeneration.current().orElse(null);
        if (generation == null || generation.getStatus() != RetrievalGenerationStatus.READY) {
            OfficialSearchResponse response = new OfficialSearchResponse(
                    searchId, RetrievalStatus.NO_MATCH, false, List.of(),
                    List.of("NO_ACTIVE_READY_GENERATION"), List.of());
            if (storeContext) remember(searchId, response, Map.of(), null, 0L, 0L);
            return response;
        }

        if (!documentClaimMode && isOutOfScopeCardRequest(request)) {
            OfficialSearchResponse response = new OfficialSearchResponse(
                    searchId, RetrievalStatus.NO_MATCH, false, List.of(),
                    List.of("CARD_SCOPE_OUT_OF_SCOPE"), List.of());
            if (storeContext) remember(searchId, response, Map.of(), null, 0L, 0L);
            return response;
        }

        if (request.scenario() != null && !isSupportedScenario(request.scenario())) {
            OfficialSearchResponse response = new OfficialSearchResponse(
                    searchId, RetrievalStatus.NO_MATCH, false, List.of(),
                    List.of("UNSUPPORTED_SCENARIO"), List.of());
            if (storeContext) remember(searchId, response, Map.of(), null, 0L, 0L);
            return response;
        }

        long eligibilityStart = System.nanoTime();
        List<RetrievalCorpusSnapshotService.EligibleChunk> scopedCorpus = corpusSnapshot
                .readyChunks(generation.getId()).stream()
                .filter(chunk -> documentClaimMode ? chunk.documentClaim() : reviewedChunkIds == null
                        ? matchesNonTemporalScope(chunk, request)
                        : reviewedChunkIds.contains(chunk.sourceChunkId()))
                .toList();
        long eligibilityNanos = System.nanoTime() - eligibilityStart;
        boolean temporalUnknown = request.incidentDate() != null
                && scopedCorpus.stream().anyMatch(chunk ->
                chunk.applicabilityStartDate() == null);
        List<RetrievalCorpusSnapshotService.EligibleChunk> corpus = scopedCorpus.stream()
                .filter(chunk -> isTemporallyApplicable(chunk, request.incidentDate()))
                .toList();
        if (stages != null) stages.eligible(generation.getId(), corpus.stream()
                .map(RetrievalCorpusSnapshotService.EligibleChunk::sourceChunkId).toList());
        if (corpus.isEmpty()) {
            List<String> gaps = temporalUnknown
                    ? List.of("TEMPORAL_APPLICABILITY_UNKNOWN")
                    : List.of("NO_APPROVED_READY_CORPUS_FOR_SCOPE");
            OfficialSearchResponse response = new OfficialSearchResponse(
                    searchId, RetrievalStatus.NO_MATCH, false, List.of(),
                    gaps, List.of());
            if (storeContext) remember(searchId, response, Map.of(), null, 0L, 0L);
            return response;
        }

        Map<UUID, RetrievalCorpusSnapshotService.EligibleChunk> eligible = new HashMap<>();
        corpus.forEach(chunk -> eligible.put(chunk.sourceChunkId(), chunk));
        List<ReciprocalRankFusion.RankedHit> semantic = List.of();
        List<ReciprocalRankFusion.RankedHit> keyword = List.of();
        boolean semanticFailed = false;
        boolean keywordFailed = false;

        var semanticFailure = DocumentSearchStages.Failure.NONE;
        var keywordFailure = DocumentSearchStages.Failure.NONE;
        long semanticStart = System.nanoTime();
        try {
            KureRuntimeClient.KureRuntimeQueryResult result = kureRuntime.query(
                    new KureRuntimeClient.KureRuntimeQueryRequest(
                            generation.getId(), request.query().isBlank()
                                    ? request.institution() : request.query(),
                            documentClaimMode ? 100 : Math.min(100, request.limit()),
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
            if (stages != null) semanticFailure = DocumentSearchStages.Failure.from(exception);
            log.warn("Official retrieval semantic branch unavailable. category={}, type={}",
                    semanticFailureCategory(exception), exception.getClass().getSimpleName());
        }

        long semanticNanos = System.nanoTime() - semanticStart;
        long keywordStart = System.nanoTime();
        try {
            String keywordQuery = request.query().isBlank() ? request.institution() : request.query();
            List<SourceChunk> keywordChunks = documentClaimMode ? keywordSearch.searchDocumentClaims(keywordQuery, 100, generation.getId()) : keywordSearch.searchApproved(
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
            if (stages != null) keywordFailure = DocumentSearchStages.Failure.from(exception);
            log.warn("Official retrieval keyword branch unavailable. category=KEYWORD_RETRIEVAL_FAILED, type={}",
                    exception.getClass().getSimpleName());
        }

        long keywordNanos = System.nanoTime() - keywordStart;
        if (stages != null) {
            stages.branch(ReciprocalRankFusion.Branch.SEMANTIC, semantic, semanticFailure);
            stages.branch(ReciprocalRankFusion.Branch.KEYWORD, keyword, keywordFailure);
        }
        long fusionStart = System.nanoTime();
        List<ReciprocalRankFusion.FusedHit> fused = ReciprocalRankFusion.fuse(
                semantic, keyword, documentClaimMode ? 100 : request.limit());
        List<ReciprocalRankFusion.FusedHit> exploration = fused;
        if (stages != null) stages.fused(fused.stream().map(ReciprocalRankFusion.FusedHit::sourceChunkId).toList());
        long fusionNanos = System.nanoTime() - fusionStart;
        long relevanceStart = System.nanoTime();
        boolean unconfirmedSemantic = false;
        if (documentClaimMode) {
            Set<UUID> corroborated = keyword.stream().map(ReciprocalRankFusion.RankedHit::sourceChunkId)
                    .collect(java.util.stream.Collectors.toSet());
            boolean knownPurpose = DocumentClaimRelevance.hasKnownPurpose(request.query());
            Map<UUID, String> approvedDocumentText = new HashMap<>();
            corpus.forEach(chunk -> approvedDocumentText.merge(chunk.sourceDocumentId(), chunk.title() + " " + chunk.body(), (a, b) -> a + " " + b));
            var relevanceFiltered = fused.stream().filter(hit -> {
                var chunk = eligible.get(hit.sourceChunkId());
                var reason = chunk == null ? DocumentClaimRelevance.Reason.NOT_IN_ELIGIBLE_SET
                        : DocumentClaimRelevance.candidateReason(knownPurpose, corroborated.contains(hit.sourceChunkId()),
                                request.query(), chunk.title(), chunk.body(), chunk.parentSection(),
                                approvedDocumentText.get(chunk.sourceDocumentId()));
                if (stages != null) stages.decision(hit.sourceChunkId(), reason);
                return reason.accepted();
            }).toList();
            unconfirmedSemantic = relevanceFiltered.size() < fused.size();
            if (stages != null) stages.relevance(relevanceFiltered.stream()
                    .map(ReciprocalRankFusion.FusedHit::sourceChunkId).toList());
            fused = relevanceFiltered.stream()
                    .limit(request.limit()).toList();
        }
        // A single search term matching multiple claims does not identify which
        // subject or question the user intended. Do not turn a rank into an answer.
        var terms = java.util.regex.Pattern.compile("[\\p{L}\\p{N}]+").matcher(request.query());
        boolean singleTerm = terms.find() && !terms.find();
        long documentCount = fused.stream().map(hit -> eligible.get(hit.sourceChunkId()))
                .filter(java.util.Objects::nonNull).map(RetrievalCorpusSnapshotService.EligibleChunk::sourceDocumentId).distinct().count();
        boolean ambiguousScope = documentClaimMode && fused.size() > 1 && (singleTerm
                || (!DocumentClaimRelevance.hasKnownPurpose(request.query()) && documentCount > 1));
        // Exploratory hits are never answers: require an actual query fragment in
        // approved evidence or its title, and only use them to ask the user.
        if (documentClaimMode && !DocumentClaimRelevance.hasKnownPurpose(request.query())) {
            var fragments = java.util.regex.Pattern.compile("[\\p{L}\\p{N}]+\\s*").matcher(request.query());
            List<String> anchors = new ArrayList<>();
            while (fragments.find()) {
                String token = fragments.group().trim().replaceFirst("(에서도|에게도|으로는|에는|에도|에서|으로|에게|은|는|이|가|을|를|의|에|도|와|과)$", "");
                if (token.length() >= 2) anchors.add(token.toLowerCase(java.util.Locale.ROOT));
            }
            var exploratoryHits = exploration.stream().filter(hit -> {
                var chunk = eligible.get(hit.sourceChunkId());
                if (chunk == null) return false;
                String text = (chunk.title() + " " + chunk.body()).toLowerCase(java.util.Locale.ROOT);
                return anchors.stream().anyMatch(text::contains);
            }).limit(request.limit()).toList();
            long groups = exploratoryHits.stream().map(hit -> eligible.get(hit.sourceChunkId()).sourceDocumentId()).distinct().count();
            if ((fused.isEmpty() || ambiguousScope) && groups > 0 && !exploratoryHits.isEmpty()) { fused = exploratoryHits; ambiguousScope = true; }
        }
        // A comparison already names its subjects. Keep separately attributable
        // approved evidence for both, rather than forcing a choice of only one.
        if (documentClaimMode && request.query().matches("(?s).*(비교|차이|다른\\s*점).*")) {
            var words = java.util.regex.Pattern.compile("[\\p{L}\\p{N}]+").matcher(request.query());
            java.util.Set<String> queryTerms = new java.util.HashSet<>();
            while (words.find()) {
                String term = words.group().replaceFirst("(에서도|에게도|으로는|에는|에도|에서|으로|에게|은|는|이|가|을|를|의|에|도|와|과)$", "");
                if (term.length() >= 2) queryTerms.add(term.toLowerCase(java.util.Locale.ROOT));
            }
            // Use the eligible RRF exploration pool: the keyword-only answer
            // filter may otherwise remove one of the explicitly named subjects.
            var titles = exploration.stream().map(hit -> eligible.get(hit.sourceChunkId())).filter(java.util.Objects::nonNull)
                    .collect(java.util.stream.Collectors.toMap(RetrievalCorpusSnapshotService.EligibleChunk::sourceDocumentId,
                            c -> c.title().toLowerCase(java.util.Locale.ROOT), (a, b) -> a));
            var subjects = titles.entrySet().stream().filter(entry -> queryTerms.stream().anyMatch(term -> entry.getValue().contains(term)
                    && titles.values().stream().filter(title -> title.contains(term)).count() == 1)).map(java.util.Map.Entry::getKey)
                    .collect(java.util.stream.Collectors.toSet());
            var comparison = exploration.stream().filter(hit -> subjects.contains(eligible.get(hit.sourceChunkId()).sourceDocumentId()))
                    .filter(hit -> {
                        var chunk = eligible.get(hit.sourceChunkId());
                        return DocumentClaimRelevance.hasKnownPurpose(request.query())
                                ? !DocumentClaimRelevance.matchedPurposesInSection(request.query(), chunk.title(), chunk.body(), chunk.parentSection()).isEmpty()
                                : !DocumentClaimRelevance.availablePurposes(chunk.body()).isEmpty();
                    }).limit(request.limit()).toList();
            if (comparison.stream().map(hit -> eligible.get(hit.sourceChunkId()).sourceDocumentId()).distinct().count() >= 2) {
                fused = comparison; ambiguousScope = false;
            }
        }
        if (documentClaimMode && !fused.isEmpty() && DocumentClaimRelevance.needsContractConfirmation(request.query())) {
            ambiguousScope = true;
        }
        boolean degraded = semanticFailed || keywordFailed;
        RetrievalStatus status;
        List<String> gaps = new ArrayList<>();
        if (unconfirmedSemantic) gaps.add("SEMANTIC_RELEVANCE_UNCONFIRMED");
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
        if (ambiguousScope) {
            if (stages != null) stages.event(DocumentSearchStages.Event.AMBIGUOUS_SCOPE, null);
            status = degraded ? RetrievalStatus.TEMPORARILY_UNAVAILABLE : RetrievalStatus.NEEDS_CLARIFICATION;
            gaps.add("QUESTION_SCOPE_UNCLEAR");
        } else if (fused.isEmpty() && (semanticFailed || keywordFailed)) {
            status = RetrievalStatus.TEMPORARILY_UNAVAILABLE;
        } else if (fused.isEmpty()) {
            status = RetrievalStatus.NO_MATCH;
            if (gaps.isEmpty()) {
                gaps.add("NO_MATCHING_APPROVED_EVIDENCE");
            }
        } else {
            status = RetrievalStatus.FOUND;
        }

        long relevanceNanos = System.nanoTime() - relevanceStart;
        long finalEligibilityStart = System.nanoTime();
        Map<UUID, OfficialEvidenceCandidate> candidateById = new HashMap<>();
        List<OfficialEvidenceCandidate> candidates = new ArrayList<>();
        UUID finalGeneration = activeGeneration.currentId().orElseThrow(UnknownRetrievalCandidateException::new);
        if (!generation.getId().equals(finalGeneration)) {
            if (stages != null) stages.event(DocumentSearchStages.Event.ACTIVE_GENERATION_CHANGED, null);
            throw new UnknownRetrievalCandidateException();
        }
        Set<UUID> returnedIds = fused.stream().map(ReciprocalRankFusion.FusedHit::sourceChunkId).collect(java.util.stream.Collectors.toSet());
        Set<UUID> stillEligible = fused.isEmpty() ? Set.of() : corpusSnapshot.readyChunks(generation.getId(), returnedIds).stream()
                .map(RetrievalCorpusSnapshotService.EligibleChunk::sourceChunkId).collect(java.util.stream.Collectors.toSet());
        int rank = 1;
        for (ReciprocalRankFusion.FusedHit hit : fused) {
            if (!stillEligible.contains(hit.sourceChunkId())) {
                if (stages != null) stages.event(DocumentSearchStages.Event.READY_RECHECK_DROPPED, hit.sourceChunkId());
                continue;
            }
            RetrievalCorpusSnapshotService.EligibleChunk chunk = eligible.get(hit.sourceChunkId());
            UUID candidateId = UUID.randomUUID();
            OfficialEvidenceCandidate candidate = new OfficialEvidenceCandidate(
                    candidateId, chunk.sourceChunkId(), chunk.sourceDocumentId(), generation.getId(),
                    rank++, hit.semanticScore() == 0.0 ? null : hit.semanticScore(),
                    hit.keywordScore() == 0.0 ? null : hit.keywordScore(), hit.rrfScore(),
                    chunk.organizationName(), chunk.title(), chunk.documentVersion(),
                    chunk.parentSection(),
                    chunk.representationMetadataJson(),
                    chunk.articleReference(), chunk.pageReference(), chunk.locator(),
                    chunk.canonicalUrl(), chunk.body(), chunk.publishedAt(),
                    chunk.documentClaim() ? "NOT_VERIFIED" : null);
            candidateById.put(candidateId, candidate);
            candidates.add(candidate);
        }
        if (candidates.isEmpty() && status == RetrievalStatus.FOUND) {
            status = degraded ? RetrievalStatus.TEMPORARILY_UNAVAILABLE : RetrievalStatus.NO_MATCH;
            gaps.add("EVIDENCE_NO_LONGER_AVAILABLE");
        }
        OfficialSearchResponse response = new OfficialSearchResponse(
                searchId, status, degraded, List.of(), gaps, candidates);
        if (storeContext) remember(searchId, response, candidateById, null, 0L, 0L);
        if (!candidates.isEmpty()) {
            Set<UUID> beforeReturn = corpusSnapshot.readyChunks(generation.getId(), candidates.stream().map(OfficialEvidenceCandidate::sourceChunkId).collect(java.util.stream.Collectors.toSet())).stream()
                    .map(RetrievalCorpusSnapshotService.EligibleChunk::sourceChunkId).collect(java.util.stream.Collectors.toSet());
            if (!beforeReturn.containsAll(candidates.stream().map(OfficialEvidenceCandidate::sourceChunkId).toList())) {
                if (stages != null) candidates.stream().map(OfficialEvidenceCandidate::sourceChunkId)
                        .filter(id -> !beforeReturn.contains(id)).forEach(id -> stages.event(DocumentSearchStages.Event.FINAL_READY_RECHECK_FAILED, id));
                throw new UnknownRetrievalCandidateException();
            }
            if (!generation.getId().equals(activeGeneration.currentId().orElse(null))) {
                if (stages != null) stages.event(DocumentSearchStages.Event.ACTIVE_GENERATION_CHANGED, null);
                throw new UnknownRetrievalCandidateException();
            }
        }
        if (documentClaimMode) log.info("Document retrieval timing ms: corpus_eligibility_db={} kure={} keyword_db={} rrf={} relevance={} final_validation_and_response={} total={}",
                eligibilityNanos / 1_000_000, semanticNanos / 1_000_000, keywordNanos / 1_000_000,
                fusionNanos / 1_000_000, relevanceNanos / 1_000_000,
                (System.nanoTime() - finalEligibilityStart) / 1_000_000, (System.nanoTime() - timingStart) / 1_000_000);
        return response;
    }

    /** 이 검색에서 발급한 candidate ID에 대해서만 확장 passage를 반환한다. */
    @Transactional(readOnly = true)
    public List<SourcePassage> getPassages(UUID searchId, Collection<UUID> candidateIds) {
        if (searchId == null || candidateIds == null || candidateIds.isEmpty()) {
            throw new IllegalArgumentException("searchId and candidateIds are required");
        }
        SearchContext context = loadContext(searchId, null);
        return expand(context, candidateIds);
    }

    /** 공개 상담 flow에서 사용하는 소유권 인식 variant다. */
    @Transactional(readOnly = true)
    public List<SourcePassage> getPassages(UUID consultationId, UUID searchId,
                                           Collection<UUID> candidateIds) {
        if (consultationId == null) throw new IllegalArgumentException("consultationId is required");
        SearchContext context = loadContext(searchId, consultationId);
        return expand(context, candidateIds);
    }

    private List<SourcePassage> expand(SearchContext context, Collection<UUID> candidateIds) {
        if (context == null || candidateIds == null || candidateIds.isEmpty()) {
            throw new UnknownRetrievalCandidateException();
        }
        Set<UUID> requested = new HashSet<>(candidateIds);
        if (requested.size() != candidateIds.size()
                || !context.candidates.keySet().containsAll(requested)) {
            throw new UnknownRetrievalCandidateException();
        }
        List<SourcePassage> passages = new ArrayList<>();
        var active = activeGeneration.current().orElseThrow(UnknownRetrievalCandidateException::new);
        boolean mixedGeneration = RetrievalGenerationIndexingPersistenceService.includesDocumentClaims(active.getMetadataJson());
        Map<UUID, RetrievalCorpusSnapshotService.EligibleChunk> readyById = new HashMap<>();
        corpusSnapshot.readyChunks(active.getId()).forEach(chunk -> readyById.put(chunk.sourceChunkId(), chunk));
        Set<UUID> readyIds = readyById.keySet();
        for (UUID candidateId : candidateIds) {
            OfficialEvidenceCandidate candidate = context.candidates.get(candidateId);
            if (!active.getId().equals(candidate.retrievalGenerationId()) || !readyIds.contains(candidate.sourceChunkId()))
                throw new UnknownRetrievalCandidateException();
            var current = readyById.get(candidate.sourceChunkId());
            if (current.documentClaim() && (!current.sourceDocumentId().equals(candidate.sourceDocumentId())
                    || current.documentVersion() != candidate.documentVersion()
                    || !java.util.Objects.equals(current.body(), candidate.body())
                    || !java.util.Objects.equals(current.locator(), candidate.locator())
                    || !java.util.Objects.equals(current.canonicalUrl(), candidate.canonicalUrl())))
                throw new UnknownRetrievalCandidateException();
            Set<UUID> referencedIds = referencedChunkIds(candidate);
            List<SourceChunk> chunks = sourceChunkRepository
                    .findAllBySourceDocument_IdOrderBySequenceAsc(candidate.sourceDocumentId()).stream()
                    .filter(chunk -> chunk.getReviewStatus() == SourceChunkReviewStatus.APPROVED)
                    .filter(chunk -> chunk.getSourceDocument().getStatus() == SourceDocumentStatus.ACTIVE)
                    .filter(chunk -> mixedGeneration ? readyIds.contains(chunk.getId()) : corpusSnapshot.mayExpand(chunk, readyIds))
                    .filter(chunk -> sameExpansionUnit(chunk, candidate) || referencedIds.contains(chunk.getId()))
                    .sorted(Comparator.comparingInt(SourceChunk::getSequence)).toList();
            if (chunks.stream().noneMatch(chunk -> chunk.getId().equals(candidate.sourceChunkId()))) {
                throw new UnknownRetrievalCandidateException();
            }
            String text = chunks.stream().map(SourceChunk::getBody)
                    .reduce((left, right) -> left + "\n" + right).orElse(candidate.body());
            passages.add(new SourcePassage(UUID.randomUUID(), candidateId, candidate.sourceDocumentId(),
                    candidate.documentVersion(), chunks.stream().map(SourceChunk::getId).toList(), text,
                    candidate.articleReference(), candidate.pageReference(), candidate.locator(), candidate.canonicalUrl(),
                    current.documentClaim() ? current.publishedAt() : candidate.publishedAt(),
                    current.documentClaim() ? "NOT_VERIFIED" : candidate.currentApplicability()));
        }
        UUID latest = activeGeneration.currentId().orElseThrow(UnknownRetrievalCandidateException::new);
        if (!active.getId().equals(latest)) throw new UnknownRetrievalCandidateException();
        Set<UUID> latestReady = corpusSnapshot.readyChunks(active.getId()).stream()
                .map(RetrievalCorpusSnapshotService.EligibleChunk::sourceChunkId).collect(java.util.stream.Collectors.toSet());
        if (candidateIds.stream().map(context.candidates::get).anyMatch(c -> !latestReady.contains(c.sourceChunkId())))
            throw new UnknownRetrievalCandidateException();
        if (!active.getId().equals(activeGeneration.currentId().orElse(null)))
            throw new UnknownRetrievalCandidateException();
        return List.copyOf(passages);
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

    private boolean sameExpansionUnit(SourceChunk chunk, OfficialEvidenceCandidate candidate) {
        if (chunk.getId().equals(candidate.sourceChunkId())) {
            return true;
        }
        boolean sameArticle = candidate.articleReference() != null
                && candidate.articleReference().equals(chunk.getArticleReference());
        boolean sameParent = candidate.parentSection() != null
                && candidate.parentSection().equals(chunk.getParentSection());
        // 상위 section chunk를 명시적 condition/exception chunk와 함께 유지한다.
        // 확장은 하나의 immutable document version으로 제한하므로 다른 source의
        // 비슷한 문구가 passage에 포함될 수 없다.
        boolean heading = chunk.getArticleReference() == null;
        boolean explicitConditionOrException = chunk.getBody() != null
                && (chunk.getBody().contains("조건")
                || chunk.getBody().contains("예외")
                || chunk.getBody().contains("단서")
                || chunk.getBody().contains("다만"));
        return sameArticle || (sameParent && (heading || explicitConditionOrException));
    }

    /** 검토된 chunk metadata가 제공한 명시적 UUID link만 읽는다. */
    private Set<UUID> referencedChunkIds(OfficialEvidenceCandidate candidate) {
        if (candidate.representationMetadataJson() == null
                || candidate.representationMetadataJson().isBlank()) {
            return Set.of();
        }
        try {
            JsonNode root = JsonMapper.builder().build()
                    .readTree(candidate.representationMetadataJson());
            JsonNode references = root == null ? null : root.get("referencedChunkIds");
            if (references == null || !references.isArray()) {
                return Set.of();
            }
            Set<UUID> result = new HashSet<>();
            for (JsonNode reference : references) {
                if (reference != null && reference.isString()) {
                    try {
                        result.add(UUID.fromString(reference.asString()));
                    } catch (IllegalArgumentException ignored) {
                        // 유효하지 않은 명시적 link는 무시하며 추론하지 않는다.
                    }
                }
            }
            return Set.copyOf(result);
        } catch (RuntimeException ignored) {
            return Set.of();
        }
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

    private void trimContexts() {
        if (legacyContexts.size() <= 1000) {
            return;
        }
        legacyContexts.entrySet().stream()
                .sorted(Comparator.comparing(entry -> entry.getValue().createdAt))
                .limit(legacyContexts.size() - 1000L)
                .map(Map.Entry::getKey)
                .forEach(legacyContexts::remove);
    }

    private void remember(UUID searchId, OfficialSearchResponse response,
                          Map<UUID, OfficialEvidenceCandidate> candidates,
                          UUID consultationId, long caseRevision, long answerRevision) {
        if (persistentContextRepository == null || jsonMapper == null) {
            legacyContexts.put(searchId, new SearchContext(response, candidates));
            trimContexts();
            return;
        }
        try {
            Consultation consultation = consultationId == null || consultationRepository == null
                    ? null : consultationRepository.findById(consultationId).orElse(null);
            Account account = accountSessionService == null
                    ? null : accountSessionService.currentAccount().orElse(null);
            if (account == null && consultation != null) {
                account = consultation.getAccount();
            }
            com.financialhelper.source.RetrievalGeneration generation = candidates.values().stream()
                    .findFirst()
                    .map(candidate -> retrievalGenerationRepository == null ? null
                            : retrievalGenerationRepository.findById(candidate.retrievalGenerationId()).orElse(null))
                    .orElse(null);
            OffsetDateTime created = OffsetDateTime.now(ZoneOffset.UTC);
            persistentContextRepository.save(new PersistentSearchContext(
                    searchId, consultation, account, caseRevision, answerRevision, generation,
                    jsonMapper.writeValueAsString(response), jsonMapper.writeValueAsString(response.candidates()),
                    created, created.plus(contextTtl)));
        } catch (RuntimeException exception) {
            // persistence 실패가 production에서 binding되지 않은 context를 노출해서는 안 된다.
            // in-memory fallback은 생성자 기반 unit test로 제한한다.
            if (consultationId == null) {
                legacyContexts.put(searchId, new SearchContext(response, candidates));
            } else {
                throw new IllegalStateException("search context persistence failed", exception);
            }
        }
    }

    private SearchContext loadContext(UUID searchId, UUID consultationId) {
        if (persistentContextRepository != null && jsonMapper != null) {
            Optional<PersistentSearchContext> stored = consultationId == null
                    ? persistentContextRepository.findByIdAndExpiresAtAfter(
                    searchId, OffsetDateTime.now(ZoneOffset.UTC))
                    : persistentContextRepository.findByIdAndConsultation_IdAndExpiresAtAfter(
                    searchId, consultationId, OffsetDateTime.now(ZoneOffset.UTC));
            if (stored.isPresent()) {
                PersistentSearchContext context = stored.get();
                if (consultationId != null && context.getConsultation() != null) {
                    Consultation consultation = context.getConsultation();
                    if (consultation.getCaseInputRevision() != context.getCaseInputRevision()
                            || consultation.getFollowUpAnswerRevision() != context.getFollowUpAnswerRevision()) {
                        throw new UnknownRetrievalCandidateException();
                    }
                    if (context.getAccount() != null) {
                        UUID currentAccountId = accountSessionService == null
                                ? null : accountSessionService.currentAccountId().orElse(null);
                        if (currentAccountId == null || !currentAccountId.equals(context.getAccount().getId())) {
                            throw new UnknownRetrievalCandidateException();
                        }
                    }
                }
                try {
                    JsonNode root = jsonMapper.readTree(context.getCandidatesJson());
                    Map<UUID, OfficialEvidenceCandidate> candidates = new HashMap<>();
                    if (root != null && root.isArray()) {
                        for (JsonNode node : root) {
                            OfficialEvidenceCandidate candidate = jsonMapper.treeToValue(
                                    node, OfficialEvidenceCandidate.class);
                            candidates.put(candidate.candidateId(), candidate);
                        }
                    }
                    return new SearchContext(null, candidates, context.getCreatedAt());
                } catch (RuntimeException ignored) {
                    throw new UnknownRetrievalCandidateException();
                }
            }
        }
        return legacyContexts.get(searchId);
    }

    private record SearchContext(
            OfficialSearchResponse response,
            Map<UUID, OfficialEvidenceCandidate> candidates,
            OffsetDateTime createdAt
    ) {
        private SearchContext(OfficialSearchResponse response,
                              Map<UUID, OfficialEvidenceCandidate> candidates) {
            this(response, Map.copyOf(candidates), OffsetDateTime.now(ZoneOffset.UTC));
        }
    }
}
