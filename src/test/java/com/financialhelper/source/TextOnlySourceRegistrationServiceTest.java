package com.financialhelper.source;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class TextOnlySourceRegistrationServiceTest {
    private static final String DOMAIN = "official.example";
    private static final String ORIGIN = "https://www." + DOMAIN;
    private final UUID id = UUID.randomUUID();
    private final SourceRegistryRepository registries = mock(SourceRegistryRepository.class);
    private final OfficialSourceDomainRepository domains = mock(OfficialSourceDomainRepository.class);
    private final SourceContentFetcher fetcher = mock(SourceContentFetcher.class);
    private final TextOnlySourceRegistrationService registration = new TextOnlySourceRegistrationService(
            registries, mock(SourceDocumentRepository.class), mock(org.springframework.jdbc.core.JdbcTemplate.class),
            domains, fetcher, new HtmlSourceDocumentParser(), new SourceUrlPolicy());

    private void givenRegisteredHtml(String path, String head, String body) {
        var registry = mock(SourceRegistry.class);
        String url = ORIGIN + path;
        when(registry.getId()).thenReturn(id);
        when(registry.isEnabled()).thenReturn(true);
        when(registry.getCanonicalUrl()).thenReturn(url);
        when(registry.getOfficialDomain()).thenReturn(DOMAIN);
        when(registry.getAcquisitionType()).thenReturn(SourceAcquisitionType.HTML);
        when(registry.getContentSelector()).thenReturn("main");
        when(registries.findById(id)).thenReturn(Optional.of(registry));
        when(domains.existsByDomainAndEnabledTrue(DOMAIN)).thenReturn(true);
        String html = "<html><head>" + head + "</head><body><main>" + body + "</main></body></html>";
        when(fetcher.fetch(SourceIngestionData.Snapshot.from(registry))).thenReturn(new SourceIngestionData.Fetched(
                url, "text/html", null, null, html.getBytes(StandardCharsets.UTF_8), OffsetDateTime.now(), 200));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "/notice | <title>시스템 점검</title> | 점검 중",
            "/notice | <title>Portal</title> | <input type=password>",
            "/notice | <meta http-equiv=refresh> | 잠시 후 이동합니다",
            "/sorry/notice | <title>Portal</title> | 이용 제한",
            "/SIGNIN.html | <title>Portal</title> | 인증이 필요합니다"
    })
    void rejectsUnavailablePagesBeforeContentExtraction(String path, String head, String body) {
        givenRegisteredHtml(path, head, body);
        assertThatThrownBy(() -> registration.fetchCandidate(id))
                .isInstanceOf(SourceReviewException.class).extracting("code").isEqualTo("SOURCE_ERROR_PAGE");
    }

    @Test void keepsARegularNoticeThatMentionsSignInInItsBody() {
        String body = "공식문서의 본문에서 로그인 방법을 설명합니다. ".repeat(10);
        givenRegisteredHtml("/notice", "<title>서비스 이용 안내</title>", body);
        var fetched = registration.fetchCandidate(id);
        assertThat(fetched.title()).isEqualTo("서비스 이용 안내");
        assertThat(fetched.html()).contains(body.strip());
    }
}
