package org.example;

import org.junit.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ThreadLocalRandom;

class DeviceStressTest {

    private static final String URL_TEMPLATE = "http://localhost:8080/api/devices/%d";
    private static final int MIN_ID = 1;
    private static final int MAX_ID = 2500;

    @Test
    void stressTestDevicesEndpoint() throws Exception {
        final int threads = 30;
        final int requestsPerThread = 50;

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger fail = new AtomicInteger();

        for (int i = 0; i < threads; i++) {
            executor.submit(() -> {
                try {
                    start.await();
                    for (int j = 0; j < requestsPerThread; j++) {
                        int id = ThreadLocalRandom.current().nextInt(MIN_ID, MAX_ID + 1);
                        HttpRequest req = HttpRequest.newBuilder()
                                .uri(URI.create(String.format(URL_TEMPLATE, id)))
                                .timeout(Duration.ofSeconds(5))
                                .GET()
                                .build();
                        try {
                            HttpResponse<Void> resp = client.send(req,
                                    HttpResponse.BodyHandlers.discarding());
                            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                                ok.incrementAndGet();
                            } else {
                                fail.incrementAndGet();
                            }
                        } catch (Exception e) {
                            fail.incrementAndGet();
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        }

        long startTime = System.currentTimeMillis();
        start.countDown();
        executor.shutdown();
        executor.awaitTermination(5, TimeUnit.MINUTES);
        long elapsed = System.currentTimeMillis() - startTime;

        int total = threads * requestsPerThread;
        System.out.printf("Total=%d OK=%d FAIL=%d Time=%dms RPS=%.2f%n",
                total, ok.get(), fail.get(), elapsed, total / (elapsed / 1000.0));

        // Если хотите, чтобы тест падал при большом проценте ошибок:
        // org.junit.jupiter.api.Assertions.assertTrue(fail.get() < total * 0.05);
    }
}