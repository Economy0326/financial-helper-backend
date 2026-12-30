package com.financialhelper.retrieval;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/** Wire contract for document answers. The nested union keeps unused fields out of each decision. */
final class DocumentResponseFormat {
    private static final Map<String, ?> TEXT = Map.of("type", "string");
    static final Map<String, ?> CITATIONS = array(object(Map.of("id", TEXT, "quote", TEXT)), 1, 5);
    private static final String REVIEW_NAME = "document_review";

    private DocumentResponseFormat() {}

    static Map<String, ?> guidanceReview(GuidanceContract.Status draftStatus) {
        var approval = switch (draftStatus) {
            case FULL, PARTIAL -> checkedVerdict(draftStatus.name());
            case INSUFFICIENT -> object(Map.of("verdict", values(draftStatus.name())));
            default -> throw new IllegalArgumentException("Invalid guidance draft status");
        };
        return format(REVIEW_NAME, List.of(approval, object(Map.of("verdict", values("REJECT")))));
    }

    static Map<String, ?> guidanceReview(GuidanceContract.Status draftStatus, int blocks) {
        if (draftStatus == GuidanceContract.Status.INSUFFICIENT && blocks == 0) return guidanceReview(draftStatus);
        if ((draftStatus != GuidanceContract.Status.FULL && draftStatus != GuidanceContract.Status.PARTIAL)
                || blocks < 1 || blocks > 8) throw new IllegalArgumentException("Invalid review blocks");
        var point = Map.of("type", "integer", "minimum", 1, "maximum", blocks);
        var approval = object(Map.of("verdict", values(draftStatus.name()), "checkedPoints", array(point, blocks, blocks)));
        return format(REVIEW_NAME, List.of(approval, object(Map.of("verdict", values("REJECT")))));
    }

    static Map<String, ?> checkedVerdict(String... statuses) {
        return object(Map.of("verdict", values(statuses), "checkedPoints", array(Map.of("type", "integer"), 1, 8)));
    }

    static boolean isReview(Map<String, ?> format) {
        return format.get("json_schema") instanceof Map<?, ?> schema && REVIEW_NAME.equals(schema.get("name"));
    }

    static Map<String, ?> format(String name, List<Map<String, ?>> variants) {
        return Map.of("type", "json_schema", "json_schema", Map.of("name", name, "strict", true,
                "schema", object(Map.of("result", Map.of("anyOf", variants)))));
    }

    static Map<String, ?> object(Map<String, ?> properties) {
        // Put the discriminator first in each variant, then use stable output key order.
        var ordered = new LinkedHashMap<String,Object>();
        for (String tag : List.of("status","verdict"))
            if (properties.containsKey(tag)) ordered.put(tag,properties.get(tag));
        ordered.putAll(new TreeMap<>(properties));
        return Map.of("type", "object", "properties", ordered, "required", List.copyOf(ordered.keySet()),
                "additionalProperties", false);
    }

    static Map<String, ?> values(String... options) {
        return Map.of("type", "string", "enum", List.of(options));
    }

    static Map<String, ?> array(Map<String, ?> item, int min, int max) {
        return Map.of("type", "array", "items", item, "minItems", min, "maxItems", max);
    }
}
