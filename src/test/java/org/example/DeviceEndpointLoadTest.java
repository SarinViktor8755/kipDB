package org.example;

import org.junit.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.LongAdder;

/**
 * Нагрузочный тест GET /api/devices/{id}.
 * По умолчанию: 20 параллельных потоков, по 100 запросов на поток,
 * случайный ID прибора от 1 до 2500.
 *
 * Настройки через JVM properties:
 *   -Dstress.threads=20
 *   -Dstress.requestsPerThread=100
 *   -Dstress.baseUrl=http://localhost:8080
 */
public class DeviceEndpointLoadTest {
    private static final int DEFAULT_THREADS = 20;
    private static final int DEFAULT_REQUESTS_PER_THREAD = 100;
    private static final int MIN_DEVICE_ID = 1;
    private static final int MAX_DEVICE_ID = 2500;

    @Test
    public void loadGetDeviceEndpointWithTwentyThreads() throws Exception {
        int threadCount = Integer.getInteger("stress.threads", DEFAULT_THREADS);
        int requestsPerThread = Integer.getInteger("stress.requestsPerThread", DEFAULT_REQUESTS_PER_THREAD);
        String baseUrl = System.getProperty("stress.baseUrl", "http://localhost:8080").replaceAll("/+$", "");

        if (threadCount < 1 || requestsPerThread < 1) {
            throw new IllegalArgumentException("Количество потоков и запросов должно быть больше нуля");
        }

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch start = new CountDownLatch(1);
        LongAdder success2xx = new LongAdder();
        LongAdder notFound404 = new LongAdder();
        LongAdder other4xx = new LongAdder();
        LongAdder serverErrors5xx = new LongAdder();
        LongAdder requestErrors = new LongAdder();
        LongAdder totalLatencyMs = new LongAdder();
        List<Future<?>> tasks = new ArrayList<>();

        int totalRequests = threadCount * requestsPerThread;
        System.out.printf("\n=== HTTP STRESS TEST ===%nURL: %s/api/devices/{id}%nПотоков: %d%nЗапросов на поток: %d%nВсего запросов: %d%nДиапазон ID: %d..%d%n",
                baseUrl, threadCount, requestsPerThread, totalRequests, MIN_DEVICE_ID, MAX_DEVICE_ID);

        long testStart = System.nanoTime();
        try {
            for (int t = 0; t < threadCount; t++) {
                final int threadNumber = t + 1;
                tasks.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        for (int i = 0; i < requestsPerThread; i++) {
                            int deviceId = ThreadLocalRandom.current().nextInt(MIN_DEVICE_ID, MAX_DEVICE_ID + 1);
                            HttpRequest request = HttpRequest.newBuilder()
                                    .uri(URI.create(baseUrl + "/api/devices/" + deviceId))
                                    .timeout(Duration.ofSeconds(15))
                                    .header("Accept", "application/json")
                                    .GET()
                                    .build();
                            long requestStart = System.nanoTime();
                            try {
                                HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
                                totalLatencyMs.add((System.nanoTime() - requestStart) / 1_000_000);
                                int status = response.statusCode();
                                if (status >= 200 && status < 300) {
                                    success2xx.increment();
                                } else if (status == 404) {
                                    // Прибор с таким ID может отсутствовать: сервер при этом ответил штатно.
                                    notFound404.increment();
                                } else if (status >= 400 && status < 500) {
                                    other4xx.increment();
                                } else if (status >= 500) {
                                    serverErrors5xx.increment();
                                } else {
                                    requestErrors.increment();
                                }
                            } catch (Exception e) {
                                totalLatencyMs.add((System.nanoTime() - requestStart) / 1_000_000);
                                requestErrors.increment();
                                System.err.printf("[Поток %02d] Ошибка запроса к ID %d: %s%n",
                                        threadNumber, deviceId, e.getClass().getSimpleName() + ": " + e.getMessage());
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        requestErrors.increment();
                    }
                }));
            }

            ready.await();
            testStart = System.nanoTime();
            start.countDown();
            for (Future<?> task : tasks) {
                task.get();
            }
        } finally {
            start.countDown();
            pool.shutdownNow();
        }

        long elapsedMs = Math.max(1, (System.nanoTime() - testStart) / 1_000_000);
        long completed = success2xx.sum() + notFound404.sum() + other4xx.sum()
                + serverErrors5xx.sum() + requestErrors.sum();
        double avgLatency = completed == 0 ? 0 : (double) totalLatencyMs.sum() / completed;
        double requestsPerSecond = completed * 1000.0 / elapsedMs;

        System.out.println("\n========== РЕЗУЛЬТАТ ==========");
        System.out.printf("Завершено запросов:       %d / %d%n", completed, totalRequests);
        System.out.printf("Успешные ответы 2xx:      %d%n", success2xx.sum());
        System.out.printf("Не найдено (404):         %d%n", notFound404.sum());
        System.out.printf("Другие ответы 4xx:        %d%n", other4xx.sum());
        System.out.printf("Ошибки сервера 5xx:        %d%n", serverErrors5xx.sum());
        System.out.printf("Ошибки соединения/таймаут: %d%n", requestErrors.sum());
        System.out.printf("Средняя задержка:         %.2f мс%n", avgLatency);
        System.out.printf("Пропускная способность:   %.2f запросов/сек%n", requestsPerSecond);
        System.out.printf("Время теста:              %d мс%n", elapsedMs);
        System.out.println("===============================\n");

        org.junit.Assert.assertEquals("Все запросы должны завершиться", totalRequests, completed);
        org.junit.Assert.assertEquals("Не должно быть ошибок HTTP 5xx", 0L, serverErrors5xx.sum());
        org.junit.Assert.assertEquals("Не должно быть ошибок соединения/таймаутов", 0L, requestErrors.sum());
    }
}
