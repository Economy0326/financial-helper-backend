package com.financialhelper.source;

import com.financialhelper.account.AccountProvider;
import com.financialhelper.account.AccountPrincipal;
import com.financialhelper.account.AccountSessionService;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.time.OffsetDateTime;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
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
    @MockitoBean(name="pinnedOfficialSourceContentFetcher")
    SourceContentFetcher fixtureOrigin;

    @MockitoBean com.financialhelper.retrieval.DocumentHybridSearch search;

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

    @Test void changedPreviewCannotPublish(@Autowired ApplicationContext context) {
        var jdbc = context.getBean(JdbcTemplate.class);
        var key = UUID.randomUUID().toString();
        var account = context.getBean(AccountSessionService.class)
                .createSession(AccountProvider.NAVER, key, "합성 검토").account();
        jdbc.update("insert into source_reviewer_grant(account_id,granted_by) values (?,'synthetic')", account.getId());
        var principal = new AccountPrincipal(account.getId(),AccountProvider.NAVER,key);
        var security = SecurityContextHolder.getContext();
        security.setAuthentication(new UsernamePasswordAuthenticationToken(principal,null,List.of()));
        try {
            var web = context.getBean(ManagedDocumentController.class);
            String url = "https://m.korea.kr/briefing/pressReleaseView.do?newsId=123456789";
            var html = new AtomicReference<>(KoreaPolicyNewsTest.previewPage());
            when(fixtureOrigin.fetch(any())).thenAnswer(call ->
                    new SourceIngestionData.Fetched(url, "text/html", null, null,
                            html.get().getBytes(StandardCharsets.UTF_8), OffsetDateTime.now(), 200));
            var request = new ManagedDocumentController.PreviewRequest(url+"&utm_source=chatgpt.com",null,true,null,null);
            var preview = web.newsPreview(request);
            assertThat(preview.basisUrl()).isEqualTo(url);
            assertThatThrownBy(() -> web.register(new ManagedDocumentController.Registration(
                    url,true,url,"수동 입력",null,null,null))).isInstanceOf(SourceReviewException.class);
            html.set(html.get().replace("2026.06.01", "2026.06.02"));
            assertThatThrownBy(() -> web.register(new ManagedDocumentController.Registration(
                    url,true,null,null,null,preview.reviewedBodySha256(),preview.reviewedEditionSha256())))
                    .isInstanceOfSatisfying(SourceReviewException.class, ex ->
                            assertThat(ex.getCode()).isEqualTo("SOURCE_DOCUMENT_VERSION_CHANGED"));
            assertThat(jdbc.queryForObject("""
                    select count(*) from source_document d join source_registry r on r.id=d.source_registry_id where r.canonical_url=?
                    """,Integer.class,url)).isZero();

            var updated = web.newsPreview(request);
            when(search.rebuildManaged(any(), org.mockito.ArgumentMatchers.anyLong(), any(), any(), any(), any(), any()))
                    .thenThrow(new SourceReviewException(org.springframework.http.HttpStatus.CONFLICT, "DOCUMENT_PUBLICATION_FAILED"));
            assertThatThrownBy(() -> web.register(new ManagedDocumentController.Registration(url,true,null,null,null,
                    updated.reviewedBodySha256(),updated.reviewedEditionSha256())))
                    .isInstanceOfSatisfying(SourceReviewException.class, ex ->
                            assertThat(ex.getCode()).isEqualTo("DOCUMENT_PUBLICATION_FAILED"));
            assertThat(jdbc.queryForObject("""
                    select u.basis_url from source_document_usage_review u join source_document d on d.id=u.source_document_id
                    join source_registry r on r.id=d.source_registry_id where r.canonical_url=? and u.decision='ALLOWED'
                    """, String.class, url)).isEqualTo(url);
            assertThat(context.getBean(ManagedDocumentService.class).list(0,false)).anyMatch(row ->
                    row.url().equals(url) && !row.searchable() && "DOCUMENT_PUBLICATION_FAILED".equals(row.error()));
            assertThatThrownBy(() -> web.newsPreview(request)).isInstanceOfSatisfying(SourceReviewException.class,
                    ex -> assertThat(ex.getCode()).isEqualTo("DOCUMENT_ALREADY_MANAGED"));
        } finally { SecurityContextHolder.clearContext(); }
    }

    @Test void registerSyntheticDocuments(@Autowired ApplicationContext context) throws Exception {
        new DocumentRegistrationScenario(context).verify();
    }
}
