package com.massflux.gateway.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.massflux.gateway.model.SensorPacket;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class DeliveryTest {
    @Test
    void retriesOverloadAndArchivesRejectedPartialBatch(@TempDir Path dir) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new LinkedBlockingQueue<byte[]>();
        var count = new AtomicInteger();
        server.createContext("/api/telemetry/batch", exchange -> {
            requests.add(exchange.getRequestBody().readAllBytes());
            int n = count.incrementAndGet();
            exchange.sendResponseHeaders(n == 1 ? 503 : n == 2 ? 400 : 204, -1);
            exchange.close();
        });
        server.start();
        var mapper = new ObjectMapper();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            var service = new RestApiService(url, 1, 32, 2, dir, mapper);
            service.sendTelemetry(SensorPacket.builder().deviceId("test").valueX(12).build());
            service.close();
            assertThat(count.get()).isEqualTo(2);
            assertThat(requests.remove()).isEqualTo(requests.remove());
            try (var files = Files.list(dir)) {
                var file = files.findFirst().orElseThrow();
                var saved = mapper.readTree(file.toFile());
                assertThat(saved.at("/body/0/valueX").asInt()).isEqualTo(12);
                var response = org.springframework.web.reactive.function.client.WebClient.create(url)
                        .post().uri(saved.get("path").asText()).bodyValue(saved.get("body"))
                        .retrieve().toBodilessEntity().block(java.time.Duration.ofSeconds(5));
                assertThat(response.getStatusCode().value()).isEqualTo(204);
                assertThat(mapper.readTree(requests.remove())).isEqualTo(saved.get("body"));
            }
        } finally {
            server.stop(0);
        }
    }
}
