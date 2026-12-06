package com.financialhelper.retrieval;

import java.util.UUID;

/** 구형 후보 검색이 현재 세대와 적격성을 확인한 시점의 결과. */
public record OfficialEvidenceCandidate(
        UUID sourceChunkId,
        UUID sourceDocumentId,
        UUID retrievalGenerationId,
        int rank,
        Double semanticScore,
        Double keywordScore,
        double rrfScore,
        String organizationName,
        String title,
        int documentVersion,
        String parentSection,
        String representationMetadataJson,
        String articleReference,
        String pageReference,
        String locator,
        String canonicalUrl,
        String body,
        java.time.LocalDate publishedAt,
        String currentApplicability
) {
}
