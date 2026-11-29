package com.financialhelper.e2e;


import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BrowserE2eRetrievalStubConfigTest {
    @Test
    void queryStubKeepsGenerationAndOnlyReturnsAllowedChunks() {
        try (var context = new AnnotationConfigApplicationContext(BrowserE2eRetrievalStubConfig.class)) {
            var client = context.getBean(com.financialhelper.retrieval.KureRuntimeClient.class);
            var generation = java.util.UUID.randomUUID();
            var first = java.util.UUID.randomUUID();
            var second = java.util.UUID.randomUUID();
            var request = new com.financialhelper.retrieval.KureRuntimeClient.KureRuntimeQueryRequest(
                    generation, "synthetic query", 1, java.util.Set.of(first, second));
            var result = client.query(request);
            assertThat(result.generationId()).isEqualTo(generation);
            assertThat(result.results()).hasSize(1);
            assertThat(result.results().getFirst().sourceChunkId()).isIn(first, second);
            assertThat(result.results().getFirst().generationId()).isEqualTo(generation);
            assertThat(result.results().getFirst().rank()).isEqualTo(1);
            assertThat(client.query(request)).isEqualTo(result);
            assertThatThrownBy(client::metadata).isInstanceOf(IllegalStateException.class);
        }
    }
}
