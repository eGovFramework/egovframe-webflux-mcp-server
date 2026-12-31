package com.example.webflux.config;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class EgovMcpShutdownFilterTest {

    private final EgovMcpShutdownFilter filter = new EgovMcpShutdownFilter("/custom");

    @Test
    void shutdownAcceptsDeletesEvenAfterTheReceivingStreamCloses() throws Exception {
        Disposable first = openStream("one");
        Disposable second = openStream("two");
        var shutdown = CompletableFuture.runAsync(filter::drain);
        try {
            await().atMost(2, TimeUnit.SECONDS).until(() ->
                    status(MockServerHttpRequest.post("/custom").build(), HttpStatus.OK) == HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(status(MockServerHttpRequest.get("/custom").build(), HttpStatus.OK))
                    .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            first.dispose();
            second.dispose();
            assertThat(delete("one", HttpStatus.OK)).isEqualTo(HttpStatus.OK);
            assertThat(delete("two", HttpStatus.BAD_REQUEST)).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(shutdown).isNotDone();
            assertThat(delete("two", HttpStatus.OK)).isEqualTo(HttpStatus.OK);
            shutdown.get(2, TimeUnit.SECONDS);
        } finally {
            first.dispose();
            second.dispose();
        }
    }

    @Test
    void finishedAndUnrelatedRequestsDoNotDelayShutdown() throws Exception {
        openStream("closed").dispose();
        Disposable other = filter.filter(MockServerWebExchange.from(MockServerHttpRequest.get("/other")),
                exchange -> Mono.never()).subscribe();
        try {
            CompletableFuture.runAsync(filter::drain).get(2, TimeUnit.SECONDS);
            assertThat(status(MockServerHttpRequest.get("/other").build(), HttpStatus.OK)).isEqualTo(HttpStatus.OK);
        } finally {
            other.dispose();
        }
    }

    private Disposable openStream(String id) {
        var request = MockServerHttpRequest.get("/custom").header("Mcp-Session-Id", id);
        return filter.filter(MockServerWebExchange.from(request), exchange -> Mono.never()).subscribe();
    }

    private HttpStatusCode delete(String id, HttpStatus response) {
        return status(MockServerHttpRequest.delete("/custom").header("Mcp-Session-Id", id).build(), response);
    }

    private HttpStatusCode status(MockServerHttpRequest request, HttpStatus response) {
        var exchange = MockServerWebExchange.from(request);
        filter.filter(exchange, current -> {
            current.getResponse().setStatusCode(response);
            return current.getResponse().setComplete();
        }).block();
        return exchange.getResponse().getStatusCode();
    }
}
