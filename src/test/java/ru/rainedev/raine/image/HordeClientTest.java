package ru.rainedev.raine.image;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class HordeClientTest {

    @Test
    void waitUntilDoneFailsFastOnPermanent404() throws Exception {
        AtomicInteger checkCalls = new AtomicInteger();
        HttpServer server = startServer(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/generate/async")) {
                sendJson(exchange, 202, "{\"id\":\"job-1\"}");
            } else if (path.equals("/generate/check/job-1")) {
                checkCalls.incrementAndGet();
                sendJson(exchange, 404, "{\"message\":\"Request not found\"}");
            } else {
                sendJson(exchange, 500, "{\"message\":\"unexpected path\"}");
            }
        });
        try {
            HordeClient client = new HordeClient(
                    baseUrl(server), "test-key", List.of("model-a"),
                    Duration.ofMillis(200), Duration.ZERO, d -> { });

            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> client.generate("cat", "", 512, 512, 5.0, 20));

            assertTrue(error.getMessage().contains("404"),
                    "ошибка должна содержать код 404: " + error.getMessage());
            assertEquals(1, checkCalls.get(),
                    "при постоянной ошибке 404 опрос не должен повторяться до таймаута");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void imageUrlRetriesTransient500AndSucceeds() throws Exception {
        AtomicInteger statusCalls = new AtomicInteger();
        byte[] expectedBytes = new byte[] {1, 2, 3, 4, 5};
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/generate/async")) {
                sendJson(exchange, 202, "{\"id\":\"job-1\"}");
            } else if (path.equals("/generate/check/job-1")) {
                sendJson(exchange, 200, "{\"done\":true}");
            } else if (path.equals("/generate/status/job-1")) {
                if (statusCalls.incrementAndGet() == 1) {
                    sendJson(exchange, 500, "{\"message\":\"oops\"}");
                } else {
                    sendJson(exchange, 200, "{\"generations\":[{\"img\":\"" + url + "/image.webp\"}]}");
                }
            } else if (path.equals("/image.webp")) {
                sendBytes(exchange, 200, expectedBytes);
            } else {
                sendJson(exchange, 404, "{\"message\":\"not found\"}");
            }
        });
        server.start();
        try {
            HordeClient client = new HordeClient(
                    url + "/", "test-key", List.of("model-a"),
                    Duration.ofSeconds(5), Duration.ZERO, d -> { });

            byte[] actual = client.generate("cat", "", 512, 512, 5.0, 20);

            assertArrayEquals(expectedBytes, actual);
            assertEquals(2, statusCalls.get(),
                    "временная ошибка 500 в generate/status должна повторяться");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void downloadFollows302Redirect() throws Exception {
        byte[] expectedBytes = new byte[] {9, 8, 7, 6};
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/generate/async")) {
                sendJson(exchange, 202, "{\"id\":\"job-1\"}");
            } else if (path.equals("/generate/check/job-1")) {
                sendJson(exchange, 200, "{\"done\":true}");
            } else if (path.equals("/generate/status/job-1")) {
                sendJson(exchange, 200, "{\"generations\":[{\"img\":\"" + url + "/redirect\"}]}");
            } else if (path.equals("/redirect")) {
                exchange.getResponseHeaders().add("Location", url + "/final.webp");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
            } else if (path.equals("/final.webp")) {
                sendBytes(exchange, 200, expectedBytes);
            } else {
                sendJson(exchange, 404, "{\"message\":\"not found\"}");
            }
        });
        server.start();
        try {
            HordeClient client = new HordeClient(
                    url + "/", "test-key", List.of("model-a"),
                    Duration.ofSeconds(5), Duration.ZERO, d -> { });

            byte[] actual = client.generate("cat", "", 512, 512, 5.0, 20);

            assertArrayEquals(expectedBytes, actual);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void waitUntilDonePropagatesInterruptImmediately() throws Exception {
        AtomicInteger checkCalls = new AtomicInteger();
        AtomicInteger pauses = new AtomicInteger();
        Thread caller = Thread.currentThread();
        HttpServer server = startServer(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/generate/async")) {
                sendJson(exchange, 202, "{\"id\":\"job-1\"}");
            } else if (path.equals("/generate/check/job-1")) {
                checkCalls.incrementAndGet();
                caller.interrupt();
                sendJson(exchange, 500, "{\"message\":\"transient\"}");
            } else {
                sendJson(exchange, 404, "{\"message\":\"not found\"}");
            }
        });
        try {
            HordeClient client = new HordeClient(
                    baseUrl(server), "test-key", List.of("model-a"),
                    Duration.ofMillis(200), Duration.ZERO, d -> pauses.incrementAndGet());

            assertThrows(IllegalStateException.class,
                    () -> client.generate("cat", "", 512, 512, 5.0, 20));

            assertTrue(Thread.currentThread().isInterrupted(),
                    "флаг прерывания потока должен сохраняться");
            assertEquals(1, checkCalls.get(),
                    "после прерывания повторные опросы очереди не должны выполняться");
            assertEquals(1, pauses.get(),
                    "после прерывания цикл ожидания не должен заходить на следующую итерацию");
        } finally {
            Thread.interrupted();
            server.stop(0);
        }
    }

    @Test
    void retryingPropagatesInterruptImmediately() throws Exception {
        AtomicInteger statusCalls = new AtomicInteger();
        AtomicInteger retryPauses = new AtomicInteger();
        Thread caller = Thread.currentThread();
        HttpServer server = startServer(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/generate/async")) {
                sendJson(exchange, 202, "{\"id\":\"job-1\"}");
            } else if (path.equals("/generate/check/job-1")) {
                sendJson(exchange, 200, "{\"done\":true}");
            } else if (path.equals("/generate/status/job-1")) {
                statusCalls.incrementAndGet();
                caller.interrupt();
                sendJson(exchange, 500, "{\"message\":\"transient\"}");
            } else {
                sendJson(exchange, 404, "{\"message\":\"not found\"}");
            }
        });
        try {
            HordeClient client = new HordeClient(
                    baseUrl(server), "test-key", List.of("model-a"),
                    Duration.ofSeconds(5), Duration.ZERO, d -> {
                        if (!d.isZero()) {
                            retryPauses.incrementAndGet();
                        }
                    });

            assertThrows(IllegalStateException.class,
                    () -> client.generate("cat", "", 512, 512, 5.0, 20));

            assertTrue(Thread.currentThread().isInterrupted(),
                    "флаг прерывания потока должен сохраняться");
            assertEquals(1, statusCalls.get(),
                    "после прерывания retrying не должен выполнять повторные запросы");
            assertEquals(0, retryPauses.get(),
                    "после прерывания retrying не должен ждать паузу перед повтором");
        } finally {
            Thread.interrupted();
            server.stop(0);
        }
    }

    private static HttpServer startServer(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        server.start();
        return server;
    }

    private static String baseUrl(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void sendBytes(HttpExchange exchange, int status, byte[] bytes) throws IOException {
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
