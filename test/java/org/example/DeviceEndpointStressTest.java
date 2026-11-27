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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * JUnit 4 stress/integration test for GET /api/devices/{id}.
 *
 * Example:
 * -Dstress.threads=10
 * -Dstress.requestsPerThread=1000
 * -Dstress.baseUrl=http://localhost:8080
 */
public class DeviceEndpointStressTest {

    private static final int DEFAULT_THREADS = 1;
    private static final int DEFAULT_REQUESTS_PER_THREAD = 1_000;

    private static final int MIN_DEVICE_ID = 1;
    private static final int MAX_DEVICE_ID = 3000;

    private static final int MAX_ERROR_DETAILS = 3;

    @Test
    public void getDeviceEndpointHandlesConcurrentRequests() throws Exception {

        int threads = Integer.getInteger(
                "stress.threads",
                DEFAULT_THREADS
        );

        int requestsPerThread = Integer.getInteger(
                "stress.requestsPerThread",
                DEFAULT_REQUESTS_PER_THREAD
        );

        String baseUrl = System.getProperty(
                "stress.baseUrl",
                "http://localhost:8080"
        ).replaceAll("/+$", "");

        assertTrue("stress.threads должен быть больше 0", threads > 0);
        assertTrue(
                "stress.requestsPerThread должен быть больше 0",
                requestsPerThread > 0
        );

        int expectedRequests = Math.multiplyExact(
                threads,
                requestsPerThread
        );

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

        ExecutorService executor = Executors.newFixedThreadPool(threads);

        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);

        LongAdder success2xx = new LongAdder();
        LongAdder notFound = new LongAdder();
        LongAdder other4xx = new LongAdder();
        LongAdder errors5xx = new LongAdder();
        LongAdder transportErrors = new LongAdder();
        LongAdder latencyNanos = new LongAdder();

        LongAdder errorDetailsPrinted = new LongAdder();

        List<Future<?>> workers = new ArrayList<>();

        long startedAt = 0;

        System.out.printf(
                "%n=== KIP API STRESS TEST ===%n" +
                        "URL: %s/api/devices/{id}%n" +
                        "Method: GET%n" +
                        "Потоков: %d%n" +
                        "Запросов на поток: %d%n" +
                        "Всего запросов: %d%n" +
                        "ID приборов: %d..%d%n",
                baseUrl,
                threads,
                requestsPerThread,
                expectedRequests,
                MIN_DEVICE_ID,
                MAX_DEVICE_ID
        );

        try {

            // Создаём рабочие потоки.
            for (int worker = 0; worker < threads; worker++) {

                final int workerNumber = worker + 1;

                workers.add(executor.submit(() -> {

                    ready.countDown();

                    try {

                        // Все потоки стартуют одновременно.
                        start.await();

                        for (int i = 0; i < requestsPerThread; i++) {

                            int id = ThreadLocalRandom.current()
                                    .nextInt(
                                            MIN_DEVICE_ID,
                                            MAX_DEVICE_ID + 1
                                    );

                            URI uri = URI.create(
                                    baseUrl + "/api/devices/" + id
                            );

                            HttpRequest request = HttpRequest.newBuilder()
                                    .uri(uri)
                                    .timeout(Duration.ofSeconds(15))
                                    .header("Accept", "application/json")
                                    .GET()
                                    .build();

                            long requestStarted = System.nanoTime();

                            try {

                                HttpResponse<String> response = client.send(
                                        request,
                                        HttpResponse.BodyHandlers.ofString()
                                );

                                latencyNanos.add(
                                        System.nanoTime() - requestStarted
                                );

                                int status = response.statusCode();

                                if (status >= 200 && status < 300) {

                                    success2xx.increment();

                                } else if (status == 404) {

                                    notFound.increment();

                                } else if (status >= 400 && status < 500) {

                                    other4xx.increment();

                                } else if (status >= 500) {

                                    errors5xx.increment();

                                } else {

                                    transportErrors.increment();

                                }

                                // Показываем первые три ошибочных ответа.
                                if (status >= 400) {

                                    long errorNumber =
                                            errorDetailsPrinted.sum();

                                    if (errorNumber < MAX_ERROR_DETAILS) {

                                        errorDetailsPrinted.increment();

                                        System.err.printf(
                                                "%n[HTTP ERROR] Поток: %d%n" +
                                                        "Status: %d%n" +
                                                        "URL: %s%n" +
                                                        "Response body: %s%n",
                                                workerNumber,
                                                status,
                                                uri,
                                                response.body()
                                        );
                                    }
                                }

                            } catch (Exception e) {

                                latencyNanos.add(
                                        System.nanoTime() - requestStarted
                                );

                                transportErrors.increment();

                                long errorNumber =
                                        errorDetailsPrinted.sum();

                                if (errorNumber < MAX_ERROR_DETAILS) {

                                    errorDetailsPrinted.increment();

                                    System.err.printf(
                                            "%n[CONNECTION ERROR] Поток: %d%n" +
                                                    "ID: %d%n" +
                                                    "URL: %s%n" +
                                                    "Ошибка: %s%n",
                                            workerNumber,
                                            id,
                                            uri,
                                            e
                                    );
                                }
                            }
                        }

                    } catch (InterruptedException e) {

                        Thread.currentThread().interrupt();
                        transportErrors.increment();
                    }
                }));
            }

            // Ожидаем готовности всех потоков.
            ready.await();

            startedAt = System.nanoTime();

            // Одновременный запуск.
            start.countDown();

            // Ожидаем завершения всех работников.
            for (Future<?> worker : workers) {
                worker.get();
            }

        } finally {

            start.countDown();
            executor.shutdownNow();
        }

        long elapsedNanos = Math.max(
                1L,
                System.nanoTime() - startedAt
        );

        long completed =
                success2xx.sum()
                        + notFound.sum()
                        + other4xx.sum()
                        + errors5xx.sum()
                        + transportErrors.sum();

        double averageMs = completed == 0
                ? 0
                : latencyNanos.sum() / 1_000_000.0 / completed;

        double requestsPerSecond =
                completed * 1_000_000_000.0 / elapsedNanos;

        System.out.println("\n========== RESULTS ==========");

        System.out.printf(
                "Completed:       %d / %d%n",
                completed,
                expectedRequests
        );

        System.out.printf(
                "HTTP 2xx:        %d%n",
                success2xx.sum()
        );

        System.out.printf(
                "HTTP 404:        %d%n",
                notFound.sum()
        );

        System.out.printf(
                "Other HTTP 4xx:  %d%n",
                other4xx.sum()
        );

        System.out.printf(
                "HTTP 5xx:        %d%n",
                errors5xx.sum()
        );

        System.out.printf(
                "Connection errs: %d%n",
                transportErrors.sum()
        );

        System.out.printf(
                "Average latency: %.2f ms%n",
                averageMs
        );

        System.out.printf(
                "Throughput:      %.2f req/s%n",
                requestsPerSecond
        );

        System.out.printf(
                "Duration:        %.2f s%n",
                elapsedNanos / 1_000_000_000.0
        );

        System.out.println("=============================\n");

        assertEquals(
                "Должны завершиться все запросы",
                expectedRequests,
                completed
        );

        assertEquals(
                "Сервер не должен возвращать HTTP 5xx",
                0L,
                errors5xx.sum()
        );

        assertEquals(
                "Не должно быть ошибок соединения или тайм-аутов",
                0L,
                transportErrors.sum()
        );
    }
}