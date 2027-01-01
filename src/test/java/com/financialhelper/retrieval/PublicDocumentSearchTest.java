package com.financialhelper.retrieval;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PublicDocumentSearchTest {
    @Test
    void timedOutWorkKeepsBothSlotsUntilTheRuntimeActuallyReturns() throws Exception {
        var hybrid = mock(DocumentHybridSearch.class);
        var catalog = mock(PublicDocumentCatalog.class);
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var completed = new CountDownLatch(2);
        when(hybrid.searchPublic("slow")).thenAnswer(call -> {
            entered.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("search did not finish");
            return null;
        });
        when(catalog.display(null)).thenAnswer(call -> {
            completed.countDown();
            return List.of();
        });
        var service = new PublicDocumentSearch(hybrid, catalog, Duration.ofMillis(300));
        try (var callers = Executors.newFixedThreadPool(2)) {
            Callable<String> slow = () -> catchThrowableOfType(GuidanceApiException.class,
                    () -> service.find("slow")).getCode();
            var first = callers.submit(slow);
            var second = callers.submit(slow);
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(first.get(3, TimeUnit.SECONDS)).isEqualTo("DOCUMENT_SEARCH_TIMEOUT");
            assertThat(second.get(3, TimeUnit.SECONDS)).isEqualTo("DOCUMENT_SEARCH_TIMEOUT");
            assertThat(catchThrowableOfType(GuidanceApiException.class, () -> service.find("extra")).getCode())
                    .isEqualTo("DOCUMENT_SEARCH_BUSY");
            verify(hybrid, never()).searchPublic("extra");
            release.countDown();
            assertThat(completed.await(3, TimeUnit.SECONDS)).isTrue();
            // A completed task can signal just before its worker returns to the handoff queue.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (true) {
                try {
                    assertThat(service.find("next")).isEmpty();
                    break;
                } catch (GuidanceApiException busy) {
                    if (!busy.getCode().equals("DOCUMENT_SEARCH_BUSY") || System.nanoTime() >= deadline) throw busy;
                    Thread.sleep(5);
                }
            }
        } finally {
            release.countDown();
            service.shutdown();
        }
    }
}
