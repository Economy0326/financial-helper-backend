package com.financialhelper.health;

import com.financialhelper.account.AccountProperties;
import com.financialhelper.law.KoreanLawOpenApiProperties;
import com.financialhelper.retrieval.KureRuntimeClient;
import com.financialhelper.retrieval.KureRuntimeCompatibility;
import com.financialhelper.retrieval.KureRuntimeProperties;
import com.financialhelper.source.ActiveRetrievalGeneration;
import com.financialhelper.source.ActiveRetrievalGenerationRepository;
import com.financialhelper.source.RetrievalGeneration;
import com.financialhelper.source.RetrievalGenerationStatus;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ReadinessServiceTest {
    @Test
    void keylessSearchReadinessStillRequiresItsDatabaseAndMatchingIndex() throws Exception {
        var health = mock(HealthService.class);
        var properties = mock(KureRuntimeProperties.class);
        var runtime = mock(KureRuntimeClient.class);
        var repository = mock(ActiveRetrievalGenerationRepository.class);
        var active = mock(ActiveRetrievalGeneration.class);
        var generation = mock(RetrievalGeneration.class);
        var id = UUID.randomUUID();
        when(repository.findSingleton()).thenReturn(Optional.of(active));
        when(active.getRetrievalGeneration()).thenReturn(generation);
        when(generation.getStatus()).thenReturn(RetrievalGenerationStatus.READY);
        when(generation.getId()).thenReturn(id);
        when(generation.getReadyChunkCount()).thenReturn(2);
        when(properties.enabled()).thenReturn(true);
        when(runtime.readiness(id)).thenReturn(new KureRuntimeClient.KureRuntimeReadiness(id, true, 2, "{}"));
        var account = mock(AccountProperties.class);
        when(account.kakao()).thenReturn(mock(AccountProperties.Kakao.class));
        when(account.naver()).thenReturn(AccountProperties.Naver.disabled());
        var service = new ReadinessService(health,
                account, mock(KoreanLawOpenApiProperties.class), properties, runtime,
                mock(KureRuntimeCompatibility.class), repository);
        var mvc = MockMvcBuilders.standaloneSetup(new HealthController(health, service)).build();
        when(health.isDatabaseUp()).thenReturn(true);
        mvc.perform(get("/ready")).andExpect(status().isOk())
                .andExpect(jsonPath("$.dependencies.openai").value("DISABLED"))
                .andExpect(jsonPath("$.dependencies.kure").value("READY"));
        when(health.isDatabaseUp()).thenReturn(false);
        mvc.perform(get("/ready")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.dependencies.database").value("DOWN"));
        when(health.isDatabaseUp()).thenReturn(true);
        when(runtime.readiness(id)).thenReturn(new KureRuntimeClient.KureRuntimeReadiness(id, true, 1, "{}"));
        mvc.perform(get("/ready")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.dependencies.kure").value("ARTIFACT_MISMATCH"));
        when(runtime.metadata()).thenThrow(new IllegalStateException("synthetic runtime unavailable"));
        mvc.perform(get("/ready")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.dependencies.kure").value("UNAVAILABLE"));
    }
}
