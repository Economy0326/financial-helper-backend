package com.financialhelper.retrieval;

import com.financialhelper.account.AccountSessionService;
import com.financialhelper.account.GlobalAiBudgetGuard;
import com.financialhelper.ai.OpenAiStructuredClient;
import com.financialhelper.retrieval.DocumentClaimExplanationService.*;
import com.financialhelper.retrieval.DocumentClaimSnapshotService.*;
import com.financialhelper.source.DocumentClaimReviewerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
class DocumentAiExplanationBoundaryTest {
    private static final String QUESTION = "합성 질문 전용 표식";
    private static final String SOURCE = "별빛상품은 신청할 수 있습니다.";
    private static final String DRAFT = "별빛상품에 신청할 수 있어요.";
    private static final String CONDITION = "성인만 신청합니다.";
    private static final String EXCEPTION = "기존 계약은 제외합니다.";
    private static final String RELATED_FALLBACK = "\n" + CONDITION + "\n" + EXCEPTION;
    private final UUID account = UUID.randomUUID(), id = UUID.randomUUID(), request = UUID.randomUUID();
    private final JsonMapper json = JsonMapper.builder().build();
    private final DocumentClaimSnapshotService snapshots = mock(DocumentClaimSnapshotService.class);
    private final DocumentClaimReviewerService reviewer = mock(DocumentClaimReviewerService.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final OpenAiStructuredClient provider = mock(OpenAiStructuredClient.class);
    private final DocumentAiExplanationQuota quota = mock(DocumentAiExplanationQuota.class);
    private DocumentClaimExplanationService service;
    private Response ready;

    @BeforeEach void setup() {
        var accounts = mock(AccountSessionService.class);
        when(accounts.currentAccountId()).thenReturn(Optional.of(account));
        @SuppressWarnings("unchecked") ObjectProvider<OpenAiStructuredClient> clients = mock(ObjectProvider.class);
        when(clients.getIfAvailable()).thenReturn(provider);
        service = spy(new DocumentClaimExplanationService(snapshots, reviewer,
                accounts, jdbc, clients, json, true, true, quota, mock(GlobalAiBudgetGuard.class)));
        doReturn(new Context(DocumentClaimSnapshotService.questionDigest(id, QUESTION), UUID.randomUUID()))
                .when(service).context(id, account);
        when(quota.reserve(eq(account), eq(id), any())).thenReturn(true);
        when(quota.succeed(eq(account), any(), any())).thenAnswer(call -> call.<BooleanSupplier>getArgument(2).getAsBoolean());
        evidence(SOURCE, "합성 제목");
    }

    private void evidence(String excerpt, String title) {
        var item = new Evidence("synthetic", UUID.randomUUID(), 1, excerpt, "합성 기관", title,
                "https://example.invalid/local-only", "local-only-location", LocalDate.of(2025, 1, 1), "NOT_VERIFIED",
                List.of(new Related("CONDITION", 0, 2, CONDITION), new Related("EXCEPTION", 2, 4, EXCEPTION)));
        ready = new Response(id, "READY_CANDIDATES", List.of(item));
        when(snapshots.get(id)).thenReturn(ready);
        doReturn(true).when(service).eligible(id, ready);
    }

    private void generates(String draft) {
        when(provider.generateStructured(anyString(), anyString(), eq(GeneratedBatch.class), eq(2048L)))
                .thenReturn(new GeneratedBatch(List.of(new Generated("synthetic", draft))));
    }

    private void verdict(String verdict) {
        when(provider.generateStructured(anyString(), anyString(), eq(SemanticBatch.class), eq(1024L)))
                .thenReturn(new SemanticBatch(List.of(new SemanticDecision("synthetic", verdict))));
    }

    private void assertFallback(String reason) {
        assertThat(service.explain(id, request, QUESTION)).isEqualTo(
                new Result("FALLBACK", ready.evidence().getFirst().excerpt() + RELATED_FALLBACK, reason));
        verify(quota).fail(account, request);
        verify(quota, never()).succeed(any(), any(), any());
    }

    @Test void bothProviderInputsContainOnlyApprovedExplanationFields() {
        generates(DRAFT);
        verdict("SUPPORTED");
        assertThat(service.explain(id, request, QUESTION).status()).isEqualTo("AI_EXPLANATION");
        var input = ArgumentCaptor.forClass(String.class);
        var instructions = ArgumentCaptor.forClass(String.class);
        verify(provider).generateStructured(instructions.capture(), input.capture(), eq(GeneratedBatch.class), eq(2048L));
        verify(provider).generateStructured(instructions.capture(), input.capture(), eq(SemanticBatch.class), eq(1024L));
        var generation = json.readTree(input.getAllValues().getFirst());
        var verification = json.readTree(input.getAllValues().getLast());
        assertThat(generation.propertyNames()).containsExactlyInAnyOrder("generation", "evidence");
        assertThat(verification.propertyNames()).containsExactlyInAnyOrder("explanations", "evidence");
        assertThat(verification.get("evidence")).isEqualTo(generation.get("evidence"));
        var evidence = generation.get("evidence").get(0);
        assertThat(evidence.propertyNames()).containsExactlyInAnyOrder("claimId", "title", "organizationName",
                "publishedAt", "currentApplicability", "excerpt", "related");
        assertThat(evidence.get("related").get(0).propertyNames()).containsExactlyInAnyOrder("role", "text");
        assertThat(evidence.toString()).contains(SOURCE, CONDITION, EXCEPTION, "NOT_VERIFIED");
        assertThat(verification.get("explanations").get(0).get("explanation").asString()).isEqualTo(DRAFT);
        for (var parts : List.of(input.getAllValues(), instructions.getAllValues())) {
            for (String part : parts) assertThat(part).doesNotContain(QUESTION, account.toString(), request.toString(),
                    id.toString(), "local-only", DocumentClaimSnapshotService.questionDigest(id, QUESTION));
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter='|', value={
            "한도는 3만 원입니다.|한도는 4만 원입니다.",
            "한도는 3만 원입니다.|한도는 3억 원입니다.",
            "한도는 3백만 원입니다.|한도는 3백억 원입니다.",
            "적용 기간은 3주입니다.|적용 기간은 3분기입니다.",
            "2025년 3월 4일부터 2026년 5월 6일까지입니다.|2025년 5월 4일부터 2026년 3월 6일까지입니다."
    })
    void changedQuantitiesNeverReachSemanticVerification(String source, String draft) {
        evidence(source, "합성 제목");
        generates(draft);
        verdict("SUPPORTED");
        assertFallback("VALIDATION_FAILED");
        verify(provider, never()).generateStructured(anyString(), anyString(), eq(SemanticBatch.class), anyLong());
    }

    @ParameterizedTest
    @CsvSource(delimiter='|', value={
            "한도는 5만원 이하입니다.|한도는 5만원 이상입니다.",
            "잔액이 5만원 초과인 경우입니다.|잔액이 5만원 미만인 경우입니다.",
            "신규 계약에는 적용되지 않습니다.|신규 계약에 적용됩니다.",
            "성인만 신청하며 기존 계약은 제외합니다.|누구나 신청합니다.",
            "별빛상품에 적용합니다.|달빛상품에도 적용합니다.",
            "신청서를 검토합니다.|당신의 신청은 반드시 승인됩니다.",
            "온라인으로 신청합니다.|온라인으로 신청하면 기념품도 받습니다."
    })
    void rejectedMeaningReturnsOnlyOriginalEvidence(String source, String draft) {
        evidence(source, "합성 제목");
        generates(draft);
        verdict("UNSUPPORTED");
        assertFallback("VALIDATION_FAILED");
        var body = ArgumentCaptor.forClass(String.class);
        verify(provider).generateStructured(anyString(), body.capture(), eq(SemanticBatch.class), anyLong());
        assertThat(body.getValue()).contains(source, draft, CONDITION, EXCEPTION);
    }

    @Test void privateMetadataStopsBothCallsBeforeReservation() {
        evidence(SOURCE, "합성 제목 contact@example.invalid");
        generates(DRAFT);
        verdict("SUPPORTED");
        assertThat(service.explain(id, request, QUESTION).status()).isEqualTo("FALLBACK");
        verifyNoInteractions(provider, quota);
    }

    @Test void oneClaimWithoutExternalRightsBlocksTheWholeBatch() {
        var allowed = ready.evidence().getFirst();
        var denied = new Evidence("other", UUID.randomUUID(), 2, "다른 합성 근거", "기관", "문서",
                null, null, null, "NOT_VERIFIED", List.of());
        var mixed = new Response(id, "READY_CANDIDATES", List.of(allowed, denied));
        when(snapshots.get(id)).thenReturn(mixed);
        for (var item : mixed.evidence()) {
            when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<org.springframework.jdbc.core.RowMapper<String>>any(),
                    eq(id), eq(item.claimId()), eq(item.documentId()), eq(item.documentVersion())))
                    .thenReturn(List.of("synthetic-hash"));
            when(reviewer.evaluateEligibility(item.documentId(), item.claimId(), "synthetic-hash", "EXTERNAL_AI"))
                    .thenReturn(new DocumentClaimReviewerService.Eligibility(item == allowed, null, "NOT_VERIFIED"));
        }
        assertThat(service.explain(id, request, QUESTION).reason()).isEqualTo("RIGHTS_UNAVAILABLE");
        verify(reviewer).evaluateEligibility(denied.documentId(), denied.claimId(), "synthetic-hash", "EXTERNAL_AI");
        verifyNoInteractions(provider, quota);
    }

    @ParameterizedTest
    @ValueSource(strings={"generation-timeout", "verification-timeout", "empty-generation", "malformed-verdict"})
    void failureReleasesReservationAndAllowsFreshRequest(String failure, org.springframework.boot.test.system.CapturedOutput log) {
        generates(DRAFT);
        verdict("SUPPORTED");
        var timeout = new IllegalStateException("synthetic-only-error", new java.net.SocketTimeoutException());
        switch (failure) {
            case "generation-timeout" -> doThrow(timeout).when(provider).generateStructured(anyString(), anyString(), eq(GeneratedBatch.class), anyLong());
            case "verification-timeout" -> doThrow(timeout).when(provider).generateStructured(anyString(), anyString(), eq(SemanticBatch.class), anyLong());
            case "empty-generation" -> generates(" ");
            case "malformed-verdict" -> verdict("UNKNOWN");
        }
        assertFallback(failure.endsWith("timeout") ? "PROVIDER_ERROR" : "VALIDATION_FAILED");
        assertThat(log.getAll()).doesNotContain("synthetic-only-error", QUESTION, SOURCE, DRAFT);
        if (failure.startsWith("generation") || failure.equals("empty-generation"))
            verify(provider, never()).generateStructured(anyString(), anyString(), eq(SemanticBatch.class), anyLong());
        // Reinstall both responses after a simulated outage without invoking the throwing stub.
        reset(provider);
        generates(DRAFT);
        verdict("SUPPORTED");
        var retry = UUID.randomUUID();
        assertThat(service.explain(id, retry, QUESTION).status()).isEqualTo("AI_EXPLANATION");
        verify(quota).succeed(eq(account), eq(retry), any());
        verify(quota, never()).fail(account, retry);
    }

    @Test void equivalentAmountAndDateCanStillBeExplained() {
        evidence("2026년 5월 4일의 한도는 3백만 원입니다.", "합성 제목");
        generates("2026-05-04 한도는 3,000,000원입니다.");
        verdict("SUPPORTED");
        assertThat(service.explain(id, request, QUESTION).status()).isEqualTo("AI_EXPLANATION");
    }

    @Test void unsafeGeneratedTextNeverReachesVerifier() {
        generates("가상 연락처 contact@example.invalid");
        assertFallback("VALIDATION_FAILED");
        verify(provider, never()).generateStructured(anyString(), anyString(), eq(SemanticBatch.class), anyLong());
    }

    @Test void privacyRejectedExcerptIsNotEchoedInFallback() {
        evidence("합성 연락처 contact@example.invalid", "합성 제목");
        var result = service.explain(id, request, QUESTION);
        assertThat(result.status()).isEqualTo("FALLBACK");
        assertThat(result.explanation()).isNull();
        verifyNoInteractions(provider, quota);
    }

    @Test void staleDuringVerificationReturnsNoEvidenceOrDraft() {
        generates(DRAFT);
        verdict("SUPPORTED");
        when(snapshots.get(id)).thenReturn(ready, ready, new Response(id, "STALE", List.of()));
        assertThat(service.explain(id, request, QUESTION)).isEqualTo(new Result("STALE", null));
        verify(quota).fail(account, request);
        verify(quota, never()).succeed(any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings={"after-generation", "after-verification", "during-quota-finalization"})
    void rightsRevocationNeverReleasesDraft(String stage) {
        generates(DRAFT);
        verdict("SUPPORTED");
        int permittedChecks = switch(stage) {
            case "after-generation" -> 1;
            case "after-verification" -> 2;
            default -> 3;
        };
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> checks.incrementAndGet() <= permittedChecks).when(service).eligible(id, ready);
        assertThat(service.explain(id, request, QUESTION)).isEqualTo(new Result("FALLBACK", SOURCE + RELATED_FALLBACK,
                permittedChecks == 3 ? "RIGHTS_OR_STATE_CHANGED" : "RIGHTS_UNAVAILABLE"));
        verify(quota).fail(account, request);
        if (permittedChecks == 1)
            verify(provider, never()).generateStructured(anyString(), anyString(), eq(SemanticBatch.class), anyLong());
    }
}
