package com.financialhelper.source;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest
@ActiveProfiles("test")
class DocumentChunkRegistrationIntegrationTest {
    @TestConfiguration
    static class TokenizerFixture {
        @Bean @Primary SourceChunkTokenizer fixtureTokenizer(SourceChunkingProperties props) {
            return new SourceChunkTokenizer() {
                public String identifier() { return props.tokenizerIdentifier(); }
                public String revision() { return props.tokenizerRevision(); }
                public int countDocumentTokens(String text) { return text.codePointCount(0, text.length()); }
            };
        }
    }

    @Test void registerSyntheticDocuments(@Autowired ApplicationContext context) throws Exception {
        new DocumentRegistrationScenario(context).verify();
    }
}
