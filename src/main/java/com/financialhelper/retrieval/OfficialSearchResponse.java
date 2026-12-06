package com.financialhelper.retrieval;

import java.util.List;

public record OfficialSearchResponse(
        RetrievalStatus status,
        boolean degraded,
        List<String> missingFacts,
        List<String> coverageGaps,
        List<OfficialEvidenceCandidate> candidates
) {
    public OfficialSearchResponse {
        missingFacts = missingFacts == null ? List.of() : List.copyOf(missingFacts);
        coverageGaps = coverageGaps == null ? List.of() : List.copyOf(coverageGaps);
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
    }
}
