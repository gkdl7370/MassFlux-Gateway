package com.massflux.gateway.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.massflux.gateway.model.SensorPacket;
import io.netty.channel.Channel;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;
import reactor.util.retry.Retry;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;

@Slf4j
@Service
public class RestApiService {
    private final WebClient client;
    private final ConnectionProvider pool;
    private final BlockingQueue<SensorPacket> queue = new ArrayBlockingQueue<>(4096);
    private final Set<Channel> paused = ConcurrentHashMap.newKeySet();
    private final Thread dispatcher;
    private final Semaphore slots;
    private final int limit, size;
    private final long waitNanos;
    private final Path failures;
    private final ObjectMapper mapper;
    private final LongAdder rejected = new LongAdder();
    private volatile boolean closing;

    public RestApiService(@Value("${api.server.url}") String url,
                          @Value("${gateway.max-in-flight:256}") int limit,
                          @Value("${gateway.batch-size:1}") int size,
                          @Value("${gateway.batch-wait-ms:2}") int wait,
                          @Value("${gateway.failures:failed-telemetry}") Path failures,
                          ObjectMapper mapper) {
        if (limit < 1 || size < 1 || size > 512 || wait < 1 || wait > 1000)
            throw new IllegalArgumentException("Invalid gateway limits");
        this.limit = limit;
        this.size = size;
        this.waitNanos = TimeUnit.MILLISECONDS.toNanos(wait);
        this.failures = failures;
        this.mapper = mapper;
        slots = new Semaphore(limit);
        pool = ConnectionProvider.builder("telemetry").maxConnections(limit)
                .pendingAcquireMaxCount(limit).maxIdleTime(Duration.ofSeconds(20)).build();
        client = WebClient.builder().baseUrl(url)
                .clientConnector(new ReactorClientHttpConnector(HttpClient.create(pool).disableRetry(true)))
                .build();
        dispatcher = new Thread(this::dispatch, "telemetry-dispatch");
        dispatcher.setDaemon(true);
        dispatcher.start();
    }

    public void sendTelemetry(SensorPacket packet) {
        if (closing || !queue.offer(packet)) {
            rejected.increment();
            log.error("Telemetry rejected: {}", rejected.sum());
        }
    }

    void throttle(Channel channel) {
        if (queue.size() < 3072) return;
        channel.config().setAutoRead(false);
        paused.add(channel);
        if (queue.size() <= 1024) resume();
    }

    private void resume() {
        for (Channel ch : paused) {
            if (paused.remove(ch) && ch.isOpen()) ch.config().setAutoRead(true);
        }
    }

    private void dispatch() {
        try {
            while (!closing || !queue.isEmpty()) {
                slots.acquire();
                SensorPacket first = queue.poll(100, TimeUnit.MILLISECONDS);
                if (first == null) {
                    slots.release();
                    continue;
                }
                List<SensorPacket> group = new ArrayList<>(size);
                group.add(first);
                long until = System.nanoTime() + waitNanos;
                while (group.size() < size) {
                    queue.drainTo(group, size - group.size());
                    if (group.size() == size || closing) break;
                    SensorPacket next = queue.poll(until - System.nanoTime(), TimeUnit.NANOSECONDS);
                    if (next == null) break;
                    group.add(next);
                }
                if (!paused.isEmpty() && queue.size() <= 1024) resume();
                forward(group);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void forward(List<SensorPacket> group) {
        String path = size == 1 ? "/api/telemetry" : "/api/telemetry/batch";
        Object payload = size == 1 ? group.get(0) : group;
        Mono.defer(() -> client.post().uri(path).bodyValue(payload).retrieve().toBodilessEntity())
                .timeout(Duration.ofSeconds(3))
                .retryWhen(Retry.fixedDelay(3, Duration.ofSeconds(2)).filter(RestApiService::retryable))
                .doOnNext(response -> {
                    if (!response.getStatusCode().is2xxSuccessful())
                        throw new IllegalStateException("Unexpected status " + response.getStatusCode());
                })
                .then()
                .onErrorResume(error -> Mono.<Void>fromRunnable(() -> archive(path, payload, error))
                        .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()))
                .doFinally(signal -> slots.release())
                .subscribe(null, error -> log.error("Failed to archive telemetry", error));
    }

    private void archive(String path, Object payload, Throwable error) {
        try {
            Files.createDirectories(failures);
            Path temp = Files.createTempFile(failures, "request-", ".tmp");
            mapper.writeValue(temp.toFile(), Map.of("path", path, "body", payload,
                    "reason", error.getClass().getSimpleName()));
            Path saved = temp.resolveSibling(temp.getFileName() + ".json");
            Files.move(temp, saved, StandardCopyOption.ATOMIC_MOVE);
            log.warn("Review before replay: {}", saved);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static boolean retryable(Throwable failure) {
        if (!(failure instanceof WebClientResponseException response)) return false;
        int status = response.getStatusCode().value();
        return status == 429 || status == 503;
    }

    @PreDestroy
    public void close() throws InterruptedException {
        closing = true;
        dispatcher.join(20000);
        if (dispatcher.isAlive() || !slots.tryAcquire(limit, 20, TimeUnit.SECONDS)) {
            dispatcher.interrupt();
            log.error("Shutdown timed out; pending telemetry may be lost");
        }
        pool.dispose();
    }
}
