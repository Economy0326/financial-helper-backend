package com.financialhelper.retrieval;

import java.util.List;
import java.util.Map;
import static com.financialhelper.retrieval.DocumentResponseFormat.*;

final class HistoricalDocumentFormats {
    private static final Map<String, ?> TEXT = Map.of("type","string");
    private static final Map<String, ?> POINTS = array(object(Map.of("explanation", TEXT, "citations", CITATIONS)), 1, 8);

    static final Map<String, ?> GENERATION = format("document_answer", List.of(
            object(Map.of("status", values("FULL"), "points", POINTS)),
            object(Map.of("status", values("PARTIAL"), "points", POINTS, "missing", array(TEXT, 1, 8))),
            object(Map.of("status", values("INSUFFICIENT"))),
            object(Map.of("status", values("CLARIFICATION"), "clarification", TEXT))));

    static final Map<String, ?> REVIEW = format("document_review", List.of(
            checkedVerdict("FULL", "PARTIAL"),
            object(Map.of("verdict", values("CLARIFICATION", "INSUFFICIENT", "REJECT")))));

    private HistoricalDocumentFormats() {}
}
