package com.massflux.gateway.core;

import com.massflux.gateway.model.SensorPacket;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.concurrent.atomic.LongAdder;
import org.springframework.web.reactive.function.client.WebClientResponseException;

@Slf4j
@Service
public class RestApiService {

    private final WebClient webClient;
    private final int limit;
    private final ArrayDeque<SensorPacket> pending = new ArrayDeque<>();
    private int active;
    final LongAdder rejected = new LongAdder();

    public RestApiService(@Value("${api.server.url}") String apiServerUrl,
                          @Value("${gateway.max-in-flight:256}") int limit) {
        if (limit < 1) throw new IllegalArgumentException("gateway.max-in-flight must be positive");
        this.limit = limit;
        this.webClient = WebClient.builder()
                .baseUrl(apiServerUrl)
                .build();
    }

    public void sendTelemetry(SensorPacket packet) {
        synchronized (pending) {
            if (active >= limit) {
                if (pending.size() < 4096) pending.addLast(packet);
                else {
                    rejected.increment();
                    log.error("Telemetry dropped: capacity exceeded, total={}", rejected.sum());
                }
                return;
            }
            active++;
        }
        forward(packet);
    }

    private void complete() {
        SensorPacket next;
        synchronized (pending) {
            next = pending.pollFirst();
            if (next == null) active--;
        }
        if (next != null) reactor.core.scheduler.Schedulers.parallel().schedule(() -> forward(next));
    }

    private void forward(SensorPacket packet) {
        Mono.defer(() -> webClient.post()
                .uri("/api/telemetry")
                .body(Mono.just(packet), SensorPacket.class)
                .retrieve()
                .toBodilessEntity())
                .timeout(Duration.ofSeconds(3))
                // 일시적 장애 시 최대 3회, 2초 간격 재시도
                .retryWhen(Retry.fixedDelay(3, Duration.ofSeconds(2))
                        .filter(RestApiService::retryable)
                        .doBeforeRetry(signal ->
                                log.warn("[API] 재시도 중 - 디바이스: {}, {}회차",
                                        packet.getDeviceId(), signal.totalRetries() + 1)))
                .doFinally(signal -> complete())
                .subscribe(
                        response -> log.debug("[API] 전송 성공 - 디바이스: {}", packet.getDeviceId()),
                        error -> log.error("[API] 최종 전송 실패 - 디바이스: {}, 원인: {}",
                                packet.getDeviceId(), error.getMessage())
                        // TODO: 3회 실패 시 로컬 파일 백업 또는 DLQ 연동
                );
    }

    static boolean retryable(Throwable failure) {
        if (!(failure instanceof WebClientResponseException response)) return false;
        int status = response.getStatusCode().value();
        return status == 429 || status == 503;
    }
}
