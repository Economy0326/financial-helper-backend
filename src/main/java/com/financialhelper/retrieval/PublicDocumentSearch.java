package com.financialhelper.retrieval;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;

@Service
final class PublicDocumentSearch {
    private final DocumentHybridSearch hybrid;
    private final PublicDocumentCatalog catalog;
    private final Duration timeout;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), Thread.ofPlatform().daemon().inheritInheritableThreadLocals(false)
                    .name("public-search-", 1).factory());

    PublicDocumentSearch(DocumentHybridSearch hybrid, PublicDocumentCatalog catalog,
                         @Value("${app.retrieval.public-search-timeout}") Duration timeout) {
        if (!timeout.isPositive()) throw new IllegalArgumentException("public-search-timeout must be positive");
        this.hybrid = hybrid;
        this.catalog = catalog;
        this.timeout = timeout;
    }

    List<PublicDocumentCatalog.Hit> find(String question) {
        try {
            var result = workers.submit(() -> catalog.display(hybrid.searchPublic(question)));
            // The HTTP caller can leave before KURE finishes. Keep the worker occupied until the search returns.
            return result.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException busy) {
            throw new GuidanceApiException(HttpStatus.TOO_MANY_REQUESTS, "DOCUMENT_SEARCH_BUSY",
                    "검색 요청이 많습니다. 잠시 후 다시 시도해 주세요.");
        } catch (TimeoutException timedOut) {
            throw new GuidanceApiException(HttpStatus.GATEWAY_TIMEOUT, "DOCUMENT_SEARCH_TIMEOUT",
                    "검색 시간이 초과되었습니다. 잠시 후 다시 시도해 주세요.");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw GuidanceApiException.unavailable();
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof KureRuntimeException || cause instanceof IllegalStateException)
                throw GuidanceApiException.unavailable();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException("Public search failed", cause);
        }
    }

    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
    }
}
