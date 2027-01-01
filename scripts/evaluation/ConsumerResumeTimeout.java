package com.financialhelper.retrieval;

import java.time.Duration;
import okhttp3.OkHttpClient;

/** Applied solely to the consented continuation's external HTTP client. */
final class ConsumerResumeTimeout {
    static boolean remaining(java.nio.file.Path out) {
        return restored(out) || out.getParent().getFileName().toString().equals("consumer-generation-remaining");
    }

    static boolean restored(java.nio.file.Path out) {
        return closeout(out) || java.util.Set.of("consumer-generation-final","consumer-minimal","consumer-final-retrieval").contains(out.getParent().getFileName().toString());
    }

    static boolean closeout(java.nio.file.Path out) {
        return out.getParent().getFileName().toString().equals("consumer-generation-closeout");
    }

    static boolean resumed(java.nio.file.Path out) {
        return remaining(out) || out.getParent().getFileName().toString().equals("consumer-generation-resume");
    }
    static OkHttpClient.Builder configure(OkHttpClient.Builder http) {
        return http.readTimeout(Duration.ofSeconds(30)).callTimeout(Duration.ofSeconds(38));
    }
}
