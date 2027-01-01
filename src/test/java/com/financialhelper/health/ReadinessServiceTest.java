package com.financialhelper.health;

import com.financialhelper.account.AccountProperties;
import com.financialhelper.law.KoreanLawOpenApiProperties;
import com.financialhelper.retrieval.KureRuntimeProperties;
import com.financialhelper.retrieval.DocumentIndexReadiness;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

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
        var search = mock(DocumentIndexReadiness.class);
        when(properties.enabled()).thenReturn(true);
        var account = mock(AccountProperties.class);
        when(account.kakao()).thenReturn(mock(AccountProperties.Kakao.class));
        when(account.naver()).thenReturn(AccountProperties.Naver.disabled());
        var service = new ReadinessService(health,
                account, mock(KoreanLawOpenApiProperties.class), properties, search);
        var mvc = MockMvcBuilders.standaloneSetup(new HealthController(health, service)).build();
        when(health.isDatabaseUp()).thenReturn(true);
        when(search.check()).thenReturn(DocumentIndexReadiness.Status.NO_ACTIVE_GENERATION);
        mvc.perform(get("/ready")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("NOT_READY"))
                .andExpect(jsonPath("$.dependencies.database").value("UP"))
                .andExpect(jsonPath("$.dependencies.kure").value("NO_ACTIVE_GENERATION"));
        when(search.check()).thenReturn(DocumentIndexReadiness.Status.READY);
        mvc.perform(get("/ready")).andExpect(status().isOk())
                .andExpect(jsonPath("$.dependencies.openai").value("DISABLED"))
                .andExpect(jsonPath("$.dependencies.kure").value("READY"));
        when(health.isDatabaseUp()).thenReturn(false);
        mvc.perform(get("/ready")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.dependencies.database").value("DOWN"));
        when(health.isDatabaseUp()).thenReturn(true);
        when(search.check()).thenReturn(DocumentIndexReadiness.Status.ARTIFACT_MISMATCH);
        mvc.perform(get("/ready")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.dependencies.kure").value("ARTIFACT_MISMATCH"));
        when(search.check()).thenThrow(new IllegalStateException("synthetic runtime unavailable"));
        mvc.perform(get("/ready")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.dependencies.kure").value("UNAVAILABLE"));
    }
}
