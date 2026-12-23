package com.financialhelper.retrieval;

import java.time.Duration;
import okhttp3.OkHttpClient;

/** Applied solely to the consented continuation's external HTTP client. */
final class ConsumerResumeTimeout {
    static OkHttpClient.Builder configure(OkHttpClient.Builder http) {
        return http.readTimeout(Duration.ofSeconds(30)).callTimeout(Duration.ofSeconds(38));
    }
}
