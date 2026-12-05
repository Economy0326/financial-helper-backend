package com.financialhelper.retrieval;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/** Wire contract for document answers. The nested union keeps unused fields out of each decision. */
final class DocumentResponseFormat {
    private static final Map<String, ?> TEXT = Map.of("type", "string");
    private static final Map<String, ?> CITATIONS = array(object(Map.of("id", TEXT, "quote", TEXT)), 1, 5);
    private static final Map<String, ?> POINTS = array(object(Map.of("explanation", TEXT, "citations", CITATIONS)), 1, 8);

    static final Map<String, ?> GENERATION = format("document_answer", List.of(
            object(Map.of("status", values("FULL"), "points", POINTS)),
            object(Map.of("status", values("PARTIAL"), "points", POINTS, "missing", array(TEXT, 1, 8))),
            object(Map.of("status", values("INSUFFICIENT"))),
            object(Map.of("status", values("CLARIFICATION"), "clarification", TEXT))));

    static final Map<String, ?> REVIEW = format("document_review", List.of(
            object(Map.of("verdict", values("FULL", "PARTIAL"),
                    "checkedPoints", array(Map.of("type", "integer"), 1, 8))),
            object(Map.of("verdict", values("CLARIFICATION", "INSUFFICIENT", "REJECT")))));

    private DocumentResponseFormat() {}

    private static Map<String, ?> format(String name, List<Map<String, ?>> variants) {
        return Map.of("type", "json_schema", "json_schema", Map.of("name", name, "strict", true,
                "schema", object(Map.of("result", Map.of("anyOf", variants)))));
    }

    private static Map<String, ?> object(Map<String, ?> properties) {
        // Put the discriminator first in each variant, then use stable output key order.
        var ordered = new LinkedHashMap<String,Object>();
        for (String tag : List.of("status","verdict"))
            if (properties.containsKey(tag)) ordered.put(tag,properties.get(tag));
        ordered.putAll(new TreeMap<>(properties));
        return Map.of("type", "object", "properties", ordered, "required", List.copyOf(ordered.keySet()),
                "additionalProperties", false);
    }

    private static Map<String, ?> values(String... options) {
        return Map.of("type", "string", "enum", List.of(options));
    }

    private static Map<String, ?> array(Map<String, ?> item, int min, int max) {
        return Map.of("type", "array", "items", item, "minItems", min, "maxItems", max);
    }
}
