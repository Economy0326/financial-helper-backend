package com.financialhelper.e2e;

import com.financialhelper.retrieval.KureRuntimeClient;
import com.financialhelper.law.KoreanLawOpenApiClient;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.util.List;
import java.time.LocalDate;
import java.util.Map;

/** Only loaded by FollowUpBrowserE2EHarness from the test runtime classpath. */
@TestConfiguration(proxyBeanMethods = false)
public class BrowserE2eRetrievalStubConfig {
    @Bean
    @Primary
    @ConditionalOnProperty(name = "app.retrieval.kure.enabled", havingValue = "false", matchIfMissing = true)
    KureRuntimeClient browserE2eKureStub() {
        return new KureRuntimeClient() {
            @Override public KureRuntimeMetadata metadata() { throw new IllegalStateException("E2E_KURE_METADATA_UNSUPPORTED"); }
            @Override public KureRuntimeBuildResult build(KureRuntimeBuildRequest request) { throw new IllegalStateException("E2E_KURE_BUILD_UNSUPPORTED"); }
            @Override public KureRuntimeReadiness readiness(java.util.UUID id) { throw new IllegalStateException("E2E_KURE_READINESS_UNSUPPORTED"); }
            @Override public KureRuntimeQueryResult query(KureRuntimeQueryRequest request) {
                var ids = request.allowedDocumentIds().stream().sorted().limit(request.topK()).toList();
                var hits = new java.util.ArrayList<KureRuntimeQueryResult.Hit>();
                for (int i = 0; i < ids.size(); i++) {
                    hits.add(new KureRuntimeQueryResult.Hit(ids.get(i), i + 1, 1.0, request.generationId()));
                }
                return new KureRuntimeQueryResult(request.generationId(), hits);
            }
        };
    }

    /** Test-only law transport fixture. Production law selection and reviewed identity checks still run. */
    @Bean
    @Primary
    KoreanLawOpenApiClient browserE2eLawStub() {
        Map<String, KoreanLawOpenApiClient.LawVersion> versions = Map.of(
                "여신전문금융업법", lawVersion("여신전문금융업법", "000536", "277267", 2025, 10, 1),
                "여신전문금융업법 시행령", lawVersion("여신전문금융업법 시행령", "004186", "285799", 2025, 10, 1),
                "전자금융거래법", lawVersion("전자금융거래법", "010199", "280277", 2025, 12, 16),
                "전자금융거래법 시행령", lawVersion("전자금융거래법 시행령", "010366", "285727", 2026, 4, 28));
        return new KoreanLawOpenApiClient() {
            @Override public List<LawVersion> searchLaw(String lawName) {
                LawVersion version = versions.get(lawName);
                if (version == null) throw new IllegalStateException("E2E_LAW_OUTSIDE_SYNTHETIC_FIXTURE");
                return List.of(version);
            }
            @Override public LawDocument getLawText(LawVersion version, String articleLocator) {
                if (versions.get(version.statuteName()) != version
                        || !List.of("제16조", "제6조의9", "제9조", "제10조", "제8조").contains(articleLocator)) {
                    throw new IllegalStateException("E2E_LAW_DOCUMENT_OUTSIDE_SYNTHETIC_FIXTURE");
                }
                return new LawDocument(version.statuteName(), version.lawIdentifier(), version.mst(),
                        articleLocator, "E2E_SYNTHETIC_ " + articleLocator + " 법령 전송 경계 테스트 문구입니다.",
                        version.promulgationDate(), version.effectiveDate(), version.derivedUrl());
            }
        };
    }

    private static KoreanLawOpenApiClient.LawVersion lawVersion(
            String name, String identifier, String mst, int year, int month, int day) {
        LocalDate effective = LocalDate.of(year, month, day);
        return new KoreanLawOpenApiClient.LawVersion(name, identifier, mst, effective, effective,
                true, "https://www.law.go.kr/DRF/lawService.do?target=law&MST=" + mst);
    }
}
