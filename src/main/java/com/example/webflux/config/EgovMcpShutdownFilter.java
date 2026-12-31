package com.example.webflux.config;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/** Netty가 포트를 닫기 전에 활성 MCP 세션의 DELETE를 받습니다. */
@Slf4j
@Component
class EgovMcpShutdownFilter implements WebFilter {

    private final PathPattern endpoint;
    private final Map<String, Integer> streams = new HashMap<>();
    private final CountDownLatch drained = new CountDownLatch(1);
    private boolean closing;

    EgovMcpShutdownFilter(@Value("${spring.ai.mcp.server.streamable-http.mcp-endpoint:/mcp}") String endpoint) {
        this.endpoint = PathPatternParser.defaultInstance.parse(endpoint);
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var request = exchange.getRequest();
        if (!endpoint.matches(request.getPath().pathWithinApplication())) {
            return chain.filter(exchange);
        }
        String id = request.getHeaders().getFirst("Mcp-Session-Id");
        HttpMethod method = request.getMethod();
        if (!admit(method, id)) {
            exchange.getResponse().setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
            return exchange.getResponse().setComplete();
        }
        Mono<Void> result = chain.filter(exchange);
        if (id != null && method == HttpMethod.GET) {
            return result.doFinally(signal -> streamEnded(id));
        }
        if (id != null && method == HttpMethod.DELETE) {
            return result.doOnSuccess(ignored -> {
                var status = exchange.getResponse().getStatusCode();
                if (status != null && status.is2xxSuccessful()) sessionDeleted(id);
            });
        }
        return result;
    }

    private synchronized boolean admit(HttpMethod method, String id) {
        if (closing) return method != HttpMethod.GET && id != null;
        if (method == HttpMethod.GET && id != null) streams.merge(id, 1, Integer::sum);
        return true;
    }

    private synchronized void streamEnded(String id) {
        // 클라이언트는 수신 스트림을 먼저 끊고 별도 연결로 DELETE를 보낼 수 있습니다.
        if (!closing) streams.computeIfPresent(id, (key, count) -> count == 1 ? null : count - 1);
    }

    private synchronized void sessionDeleted(String id) {
        streams.remove(id);
        if (closing && streams.isEmpty()) drained.countDown();
    }

    @EventListener(ContextClosedEvent.class)
    void drain() {
        synchronized (this) {
            closing = true;
            if (streams.isEmpty()) return;
        }
        try {
            if (!drained.await(5, TimeUnit.SECONDS)) {
                log.info("[MCP] 세션 종료 대기 5초가 지나 서버를 종료합니다.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
