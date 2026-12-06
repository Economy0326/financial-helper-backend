package com.financialhelper.retrieval;

import com.financialhelper.source.SourceChunk;
import com.financialhelper.source.SourceHashing;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** Reads the metadata and verifies the fingerprint of previously stored READY generations. */
final class LegacyGenerationMetadata {
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    private LegacyGenerationMetadata() {}

    static boolean searchContext(String metadata) {
        return metadata != null && JSON_MAPPER.readTree(metadata).path("searchContextV1").asBoolean(false);
    }

    static String corpusSnapshot(List<SourceChunk> chunks, boolean withContext) {
        String material = chunks.stream()
                .sorted(Comparator.comparing(chunk -> chunk.getId().toString()))
                .map(chunk -> String.join("|",
                        chunk.getId().toString(),
                        chunk.getBodySha256(),
                        chunk.getSourceDocument().getId().toString(),
                        chunk.getSourceDocument().getContentSha256()
                        ) + (withContext ? "|" + SourceHashing.sha256(java.util.Objects.toString(chunk.getSourceDocument().getTitle(), ""))
                                + "|" + SourceHashing.sha256(java.util.Objects.toString(chunk.getParentSection(), "")) : ""))
                .collect(Collectors.joining("\n"));
        return SourceHashing.sha256(material);
    }

    static boolean includesDocumentClaims(String metadataJson) {
        try {
            JsonNode root = JSON_MAPPER.readTree(metadataJson == null ? "{}" : metadataJson);
            JsonNode value = root == null ? null : root.get("includeDocumentClaims");
            if (value == null) return false;
            if (!value.isBoolean()) throw new IllegalStateException("includeDocumentClaims must be boolean");
            return value.asBoolean();
        } catch (JacksonException exception) {
            throw new IllegalStateException("retrieval generation metadata is invalid", exception);
        }
    }

    static Set<UUID> documentClaimDocumentIds(String metadataJson) {
        try {
            JsonNode values = JSON_MAPPER.readTree(metadataJson).get("documentClaimDocumentIds");
            if (values == null || !values.isArray() || values.isEmpty())
                throw new IllegalStateException("documentClaimDocumentIds must be a non-empty array");
            Set<UUID> ids = new HashSet<>();
            for (JsonNode value : values) {
                if (!value.isString() || !ids.add(UUID.fromString(value.asString())))
                    throw new IllegalStateException("documentClaimDocumentIds must contain unique UUIDs");
            }
            return Set.copyOf(ids);
        } catch (JacksonException | IllegalArgumentException exception) {
            throw new IllegalStateException("documentClaimDocumentIds are invalid", exception);
        }
    }

    static Set<UUID> chunkIds(String metadataJson) {
        try {
            JsonNode root = JSON_MAPPER.readTree(metadataJson);
            JsonNode values = root == null ? null : root.get("chunkIds");
            if (values == null) return Set.of();
            if (!values.isArray() || values.isEmpty()) {
                throw new IllegalStateException("retrieval generation chunkIds must be a non-empty array");
            }
            Set<UUID> ids = new HashSet<>();
            for (JsonNode value : values) {
                if (value == null || !value.isString()) {
                    throw new IllegalStateException("retrieval generation chunkIds must contain UUID strings");
                }
                if (!ids.add(UUID.fromString(value.asString()))) {
                    throw new IllegalStateException("retrieval generation chunkIds must be unique");
                }
            }
            return Set.copyOf(ids);
        } catch (JacksonException | IllegalArgumentException exception) {
            throw new IllegalStateException("retrieval generation chunkIds are invalid", exception);
        }
    }
}
