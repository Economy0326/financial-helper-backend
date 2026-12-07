package com.financialhelper.source;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class HttpSourceContentFetcherTest {
    private static final String DOMAIN = "official.example";
    private static final String URL = "https://www.official.example/document";
    private final SourceUrlPolicy urlPolicy = new SourceUrlPolicy();

    @Test void rejectsUnsafeRedirectWithoutRequestingTheDestination() throws Exception {
        var client = mock(HttpClient.class);
        @SuppressWarnings("unchecked") HttpResponse<java.io.InputStream> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(302);
        when(response.body()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(response.headers()).thenReturn(HttpHeaders.of(Map.of("Location", List.of("https://evil.example/steal")), (a, b) -> true));
        doReturn(response).when(client).send(any(), any(HttpResponse.BodyHandler.class));
        var actualFetcher = new HttpSourceContentFetcher(properties(), urlPolicy, client);
        var source = new SourceIngestionData.Snapshot(UUID.randomUUID(), "fixture", "fixture", DOMAIN,
                URL, SourceAcquisitionType.HTML, null);
        assertThatThrownBy(() -> actualFetcher.fetch(source)).isInstanceOf(SourceIngestionException.class)
                .extracting("code").isEqualTo("SOURCE_DOMAIN_NOT_ALLOWED");
        verify(client, times(1)).send(any(), any(HttpResponse.BodyHandler.class));
    }

    @Test void realFetcherTurnsNetworkTimeoutIntoFailure() throws Exception {
        var client = mock(HttpClient.class);
        when(client.send(any(), any(HttpResponse.BodyHandler.class))).thenThrow(new HttpTimeoutException("timeout"));
        var actualFetcher = new HttpSourceContentFetcher(properties(), urlPolicy, client);
        var source = new SourceIngestionData.Snapshot(UUID.randomUUID(), "fixture", "fixture", DOMAIN,
                URL, SourceAcquisitionType.HTML, null);
        assertThatThrownBy(() -> actualFetcher.fetch(source)).isInstanceOf(SourceIngestionException.class)
                .extracting("code").isEqualTo("SOURCE_REQUEST_TIMEOUT");
    }

    @Test void streamedResponseHasBothSizeAndTimeLimits() throws Exception {
        var client = mock(HttpClient.class);
        @SuppressWarnings("unchecked") HttpResponse<java.io.InputStream> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.headers()).thenReturn(HttpHeaders.of(Map.of("Content-Type", List.of("text/html")), (a, b) -> true));
        doReturn(response).when(client).send(any(), any(HttpResponse.BodyHandler.class));
        var shortLimits = new SourceIngestionProperties(false, Duration.ofSeconds(1),
                Duration.ofMillis(150), 10, 1, "fixture");
        var actualFetcher = new HttpSourceContentFetcher(shortLimits, urlPolicy, client);
        var source = new SourceIngestionData.Snapshot(UUID.randomUUID(), "fixture", "fixture", DOMAIN,
                URL, SourceAcquisitionType.HTML, null);
        when(response.body()).thenReturn(new ByteArrayInputStream(new byte[11]));
        assertThatThrownBy(() -> actualFetcher.fetch(source)).isInstanceOf(SourceIngestionException.class)
                .extracting("code").isEqualTo("SOURCE_RESPONSE_TOO_LARGE");
        when(response.body()).thenReturn(new java.io.InputStream() {
            @Override public int read() throws java.io.IOException {
                try { Thread.sleep(5000); return -1; }
                catch (InterruptedException interrupted) { throw new java.io.InterruptedIOException(); }
            }
        });
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(2), () ->
                assertThatThrownBy(() -> actualFetcher.fetch(source)).isInstanceOf(SourceIngestionException.class)
                        .extracting("code").isEqualTo("SOURCE_REQUEST_TIMEOUT"));
    }

    private static SourceIngestionProperties properties() {
        return new SourceIngestionProperties(false, Duration.ofSeconds(2), Duration.ofSeconds(3), 100000, 2, "fixture");
    }
}
