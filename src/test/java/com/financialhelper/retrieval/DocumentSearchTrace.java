package com.financialhelper.retrieval;

import org.springframework.mock.web.MockHttpServletResponse;

import java.util.HashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** One isolated product request. Null stage = not reached, empty list = reached with no hits. */
final class DocumentSearchTrace implements DocumentSearchStages {
    record ClaimChunk(UUID chunk, String claim) {}
    record Rank(int rank, ClaimChunk candidate) {}
    record Branch(List<Rank> ranks, Failure failure) {}
    record Decision(UUID chunk, DocumentClaimRelevance.Reason reason) {}
    record Checkpoint(Event code, UUID chunk) {}
    record Result(UUID generation, List<ClaimChunk> eligible, Branch keyword, Branch semantic,
                  List<ClaimChunk> rrf, List<ClaimChunk> accepted, List<ClaimChunk> excluded,
                  List<Decision> decisions, List<Checkpoint> events, String productStatus, List<String> evidence) {}

    private final UUID expectedGeneration;
    private final Map<UUID, String> claimByChunk;
    private UUID generation;
    private List<ClaimChunk> eligible, rrf, accepted, excluded;
    private Branch keyword, semantic;
    private final List<Decision> decisions = new ArrayList<>();
    private final List<Checkpoint> events = new ArrayList<>();

    private DocumentSearchTrace(UUID expectedGeneration, Map<UUID, String> claimByChunk) {
        this.expectedGeneration = expectedGeneration;
        this.claimByChunk = Map.copyOf(claimByChunk);
    }

    static Result observe(DocumentClaimSnapshotController controller, DocumentClaimSnapshotController.Request request,
                          UUID expectedGeneration, Map<UUID, String> claimByChunk) {
        var trace = new DocumentSearchTrace(expectedGeneration, claimByChunk);
        var output = controller.search(request, new MockHttpServletResponse(), trace);
        var evidence = output.evidence().stream().map(e -> checkedId(e.claimId())).toList();
        return new Result(trace.generation, trace.eligible, trace.keyword, trace.semantic, trace.rrf,
                trace.accepted, trace.excluded, List.copyOf(trace.decisions), List.copyOf(trace.events),
                output.status(), evidence);
    }

    private static String checkedId(String id) {
        if (id == null || !id.matches("[0-9a-f]{64}")) throw new IllegalStateException("Missing or invalid Claim ID");
        return id;
    }

    private ClaimChunk identify(UUID chunk) {
        return new ClaimChunk(chunk, checkedId(claimByChunk.get(chunk)));
    }

    public void eligible(UUID id, List<UUID> chunks) {
        if (!expectedGeneration.equals(id)) throw new IllegalStateException("Evaluation generation changed");
        generation = id;
        eligible = chunks.stream().map(this::identify).toList();
    }

    public void branch(ReciprocalRankFusion.Branch branch, List<ReciprocalRankFusion.RankedHit> hits, Failure failure) {
        var result = new Branch(hits.stream().map(h -> new Rank(h.rank(), identify(h.sourceChunkId()))).toList(), failure);
        switch (branch) {
            case KEYWORD -> keyword = result;
            case SEMANTIC -> semantic = result;
        }
    }

    public void fused(List<UUID> chunks) {
        rrf = chunks.stream().map(this::identify).toList();
    }

    public void relevance(List<UUID> chunks) {
        accepted = chunks.stream().map(this::identify).toList();
        var passed = new HashSet<>(accepted);
        excluded = rrf.stream().filter(hit -> !passed.contains(hit)).toList();
    }

    public void decision(UUID chunk, DocumentClaimRelevance.Reason reason) {
        decisions.add(new Decision(chunk, reason));
    }

    public void event(Event event, UUID chunk) { events.add(new Checkpoint(event, chunk)); }
}
