package com.financialhelper.retrieval;

import org.junit.jupiter.api.Test;

import static com.financialhelper.retrieval.DocumentRagLoopback.JSON;
import static org.assertj.core.api.Assertions.*;

class DocumentReasoningStudyTest {
    @Test void previousPaidAuthorizationDoesNotAuthorizeNewWireInputs() {
        assertThatThrownBy(DocumentReasoningStudy::manifest)
                .isInstanceOf(IllegalStateException.class).hasMessageStartingWith("Changed frozen file ");
    }

    @Test void reportsStructuralAdherenceIndependentlyOfSemanticVerdict() {
        var review=JSON.valueToTree(HistoricalDocumentFormats.REVIEW).path("json_schema").path("schema");
        assertThat(DocumentReasoningStudy.matches(review,JSON.readTree("{\"result\":{\"verdict\":\"REJECT\"}}"))).isTrue();
        assertThat(DocumentReasoningStudy.matches(review,JSON.readTree("{\"result\":{\"verdict\":\"REJECT\",\"checkedPoints\":[]}}"))).isFalse();
        assertThat(DocumentReasoningStudy.matches(review,JSON.readTree("{\"result\":{\"verdict\":\"FULL\",\"checkedPoints\":[\"1\"]}}"))).isFalse();
        var generation=JSON.valueToTree(HistoricalDocumentFormats.GENERATION).path("json_schema").path("schema");
        assertThat(DocumentReasoningStudy.matches(generation,JSON.readTree("{\"result\":{\"status\":\"INSUFFICIENT\"}}"))).isTrue();
    }
}
