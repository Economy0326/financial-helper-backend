package com.financialhelper.health;

import com.financialhelper.account.AccountProperties;
import com.financialhelper.law.KoreanLawOpenApiProperties;
import com.financialhelper.retrieval.KureRuntimeProperties;
import com.financialhelper.retrieval.DocumentIndexReadiness;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

@Service
public class ReadinessService {
    private final HealthService healthService;
    private final AccountProperties accountProperties;
    private final KoreanLawOpenApiProperties lawProperties;
    private final KureRuntimeProperties kureProperties;
    private final DocumentIndexReadiness indexReadiness;

    public ReadinessService(HealthService healthService,
                            AccountProperties accountProperties,
                            KoreanLawOpenApiProperties lawProperties,
                            KureRuntimeProperties kureProperties,
                            DocumentIndexReadiness indexReadiness) {
        this.healthService = healthService;
        this.accountProperties = accountProperties;
        this.lawProperties = lawProperties;
        this.kureProperties = kureProperties;
        this.indexReadiness = indexReadiness;
    }

    public ReadinessResult check() {
        Map<String, String> result = new LinkedHashMap<>();
        boolean database = healthService.isDatabaseUp();
        result.put("database", database ? "UP" : "DOWN");
        result.put("openai", "DISABLED");
        boolean kureReady = true;
        if (kureProperties.enabled()) {
            String kure = checkKure();
            result.put("kure", kure);
            kureReady = DocumentIndexReadiness.Status.READY.name().equals(kure);
        } else {
            result.put("kure", "DISABLED");
        }
        result.put("koreanLawOpenApi", lawProperties.enabled()
                ? (lawProperties.lawOc() == null || lawProperties.lawOc().isBlank() ? "MISSING" : "CONFIGURED")
                : "DISABLED");
        boolean kakaoConfigured = !blank(accountProperties.kakao().clientId())
                && !blank(accountProperties.kakao().clientSecret())
                && !blank(accountProperties.kakao().redirectUri());
        result.put("kakao", accountProperties.kakao().enabled()
                ? (kakaoConfigured ? "CONFIGURED" : "MISSING")
                : "DISABLED");
        boolean naverConfigured = !blank(accountProperties.naver().clientId())
                && !blank(accountProperties.naver().clientSecret())
                && !blank(accountProperties.naver().redirectUri());
        result.put("naver", accountProperties.naver().enabled()
                ? (naverConfigured ? "CONFIGURED" : "MISSING")
                : "DISABLED");
        boolean ready = database
                && (!lawProperties.enabled() || !blank(lawProperties.lawOc()))
                && (!kureProperties.enabled() || kureReady)
                && (!accountProperties.kakao().enabled() || kakaoConfigured)
                && (!accountProperties.naver().enabled() || naverConfigured);
        return new ReadinessResult(ready ? "READY" : "NOT_READY", Map.copyOf(result));
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }

    private String checkKure() {
        try {
            return indexReadiness.check().name();
        } catch (RuntimeException exception) {
            return "UNAVAILABLE";
        }
    }

    public record ReadinessResult(String status, Map<String, String> dependencies) { }
}
