package com.financialhelper.retrieval;

import org.junit.jupiter.api.Test;

import static com.financialhelper.retrieval.DocumentRagLoopback.JSON;
import static org.assertj.core.api.Assertions.*;

class DocumentReasoningStudyTest {
    @Test void previousPaidAuthorizationDoesNotAuthorizeNewWireInputs() {
        assertThatThrownBy(() -> DocumentReasoningStudy.main(new String[]{"--paid-synthetic","--approve-manifest",
                "c9a8f122e764ed768b13094cf3ae1c614ca53db9fbdddaa15c65c04b2ef8edce"}))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void reportsStructuralAdherenceIndependentlyOfSemanticVerdict() {
        var review=JSON.valueToTree(DocumentResponseFormat.REVIEW).path("json_schema").path("schema");
        assertThat(DocumentReasoningStudy.matches(review,JSON.readTree("{\"result\":{\"verdict\":\"REJECT\"}}"))).isTrue();
        assertThat(DocumentReasoningStudy.matches(review,JSON.readTree("{\"result\":{\"verdict\":\"REJECT\",\"checkedPoints\":[]}}"))).isFalse();
        assertThat(DocumentReasoningStudy.matches(review,JSON.readTree("{\"result\":{\"verdict\":\"FULL\",\"checkedPoints\":[\"1\"]}}"))).isFalse();
        var generation=JSON.valueToTree(DocumentResponseFormat.GENERATION).path("json_schema").path("schema");
        assertThat(DocumentReasoningStudy.matches(generation,JSON.readTree("{\"result\":{\"status\":\"INSUFFICIENT\"}}"))).isTrue();
    }
}
