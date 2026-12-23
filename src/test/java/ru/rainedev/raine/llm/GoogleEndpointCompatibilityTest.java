package ru.rainedev.raine.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.rainedev.raine.config.Config;

/** Совместимость с Google-ответами в массиве, откатом provider и общим эндпоинтом. */
class GoogleEndpointCompatibilityTest {

    private static final String MINIMAL = """
            api_id=1
            api_hash=test-hash
            phone=+70000000000
            llm_base_url=http://primary.invalid/v1
            llm_model=primary
            llm_api_key=test-primary-key
            embedding_model=embedding-test
            """;

    private static final String SUCCESS = """
            {"data":[{"embedding":[1,2]}],"choices":[{"message":{"role":"assistant","content":"ok"}}]}
            """;

    @TempDir Path dir;

    private final ObjectMapper mapper = new ObjectMapper();
    private final List<HttpRequest> requests = new ArrayList<>();
    private final List<JsonNode> bodies = new ArrayList<>();
    private final List<Duration> pauses = new ArrayList<>();
    private final Queue<Integer> codes = new ArrayDeque<>();
    private String error = "{\"error\":{\"message\":\"endpoint error\"}}";
    private String success = SUCCESS;
    private Path previousTranscriptDir;

    @BeforeEach
    void saveTranscriptDir() {
        previousTranscriptDir = Transcript.directory();
    }

    @AfterEach
    void restoreTranscriptDir() {
        Transcript.directory(previousTranscriptDir);
    }

    private OpenAiCompatibleClient client(String baseConfig, String extra) throws IOException {
        Transcript.directory(dir.resolve("transcript"));
        Path file = dir.resolve("config.properties");
        Files.writeString(file, baseConfig + extra);
        Config config = Config.load(file);
        return new OpenAiCompatibleClient(config, request -> {
            requests.add(request);
            bodies.add(mapper.readTree(bodyOf(request)));
            int status = codes.isEmpty() ? 200 : codes.remove();
            return new Reply(status, status == 200 ? success : error, request,
                    HttpHeaders.of(Map.of(), (a, b) -> true));
        }, pauses::add);
    }

    private OpenAiCompatibleClient client(String extra) throws IOException {
        return client(MINIMAL, extra);
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 403})
    void googleArrayQuotaErrorTriggersFallback(int status) throws Exception {
        codes.addAll(List.of(status, 200));
        error = """
                [{"error":{"code":%d,"status":"RESOURCE_EXHAUSTED","message":"Quota exceeded"}}]
                """.formatted(status);

        var response = client("fallback_model=reserve\n").chat("system", List.of(Message.user("test")), null);

        assertEquals("ok", response.text());
        assertEquals(List.of("primary", "reserve"), models());
    }

    @Test
    void googleArrayMissingThoughtSignatureTriggersRecovery() throws Exception {
        codes.addAll(List.of(429, 200));
        success = """
                {"choices":[{"message":{"role":"assistant","tool_calls":[{
                "id":"call-1","type":"function","function":{"name":"wait","arguments":"{}"},
                "extra_content":{"google":{"thought_signature":"reserve-signature"}}}]}}]}
                """;
        var client = client("fallback_model=reserve\n");
        var reserveCall = client.chat("system", List.of(), null).firstMessage().orElseThrow();

        codes.addAll(List.of(400, 200));
        success = SUCCESS;
        error = """
                [{"error":{"code":400,"message":"Function call is missing a thought_signature","status":"INVALID_ARGUMENT"}}]
                """;

        var response = client.chat("system", List.of(reserveCall, Message.toolResult("call-1", "done")), null);

        assertEquals("ok", response.text());
        assertEquals(List.of("primary", "reserve", "primary", "primary"), models());
        assertTrue(bodies.get(2).at("/messages/1/tool_calls/0/extra_content").isMissingNode());
        assertEquals("skip_thought_signature_validator",
                bodies.get(3).at("/messages/1/tool_calls/0/extra_content/google/thought_signature").asText());
    }

    @Test
    void googleArrayRetryInfoSetsRateLimitDelay() throws Exception {
        codes.addAll(List.of(429, 200));
        error = """
                [{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","details":[
                {"@type":"type.googleapis.com/google.rpc.RetryInfo","retryDelay":"12s"}]}}]
                """;

        var response = client("").chat("system", List.of(Message.user("test")), null);

        assertEquals("ok", response.text());
        assertEquals(2, requests.size());
        assertEquals(List.of(Duration.ofSeconds(12)), pauses);
    }

    @Test
    void rejectedProviderFieldRetriesWithoutProviderAndKeepsToolChoiceRequired() throws Exception {
        codes.addAll(List.of(400, 200, 200));
        error = """
                [{"error":{"code":400,"message":"Invalid JSON payload received. Unknown name \\"provider\\": Cannot find field.","status":"INVALID_ARGUMENT"}}]
                """;
        var tools = mapper.readTree("[{\"type\":\"function\",\"function\":{\"name\":\"wait\"}}]");
        var client = client("llm_provider_only=google\n");

        var first = client.chat("system", List.of(Message.user("first")), tools, LlmClient.TOOL_CHOICE_REQUIRED);
        var second = client.chat("system", List.of(Message.user("second")), tools, LlmClient.TOOL_CHOICE_REQUIRED);

        assertEquals("ok", first.text());
        assertEquals("ok", second.text());
        assertEquals(3, bodies.size());
        assertTrue(bodies.get(0).has("provider"), "первый запрос несёт provider: " + bodies.get(0));
        assertEquals("required", bodies.get(0).path("tool_choice").asText());
        assertFalse(bodies.get(1).has("provider"), "повтор должен идти без provider: " + bodies.get(1));
        assertEquals("required", bodies.get(1).path("tool_choice").asText(),
                "отказ provider не должен выключать tool_choice=required");
        assertFalse(bodies.get(2).has("provider"), "следующий вызов тоже идёт без provider: " + bodies.get(2));
        assertEquals("required", bodies.get(2).path("tool_choice").asText());
        assertTrue(pauses.isEmpty());
    }

    @Test
    void unrelatedBadRequestDoesNotTriggerProviderRecovery() throws Exception {
        codes.add(400);
        error = """
                [{"error":{"code":400,"message":"Invalid JSON payload received. Unknown name \\"temperature\\": Cannot find field.","status":"INVALID_ARGUMENT"}}]
                """;
        var client = client("llm_provider_only=google\n");

        var failure = assertThrows(LlmFailure.class,
                () -> client.chat("system", List.of(Message.user("test")), null));

        assertEquals(400, failure.status());
        assertEquals(1, requests.size(), "посторонняя 400 не должна запускать повтор без provider");
        assertTrue(bodies.getFirst().has("provider"));
    }

    @Test
    void chatAuthFailureBlocksSharedVisionAndEmbeddingNormalizedEndpoints() throws Exception {
        codes.add(401);
        String customBase = """
                api_id=1
                api_hash=test-hash
                phone=+70000000000
                llm_base_url=https://API.EXAMPLE.COM/v1/
                llm_model=primary
                llm_api_key=shared-key
                vision_base_url=https://api.example.com:443/v1
                vision_api_key=shared-key
                embedding_base_url=https://api.example.com/v1
                embedding_api_key=shared-key
                embedding_model=embedding-test
                """;
        var client = client(customBase, "");

        assertThrows(LlmFailure.class, () -> client.chat("system", List.of(Message.user("test")), null));
        assertEquals(1, requests.size());

        assertThrows(LlmFailure.class,
                () -> client.describeImage("vision", "system", "context", new byte[]{1}));
        assertThrows(LlmFailure.class, () -> client.embedding("memory"));
        assertEquals(1, requests.size(), "общий эндпоинт должен блокировать зрение и эмбеддинги без сетевых вызовов");
    }

    @Test
    void concurrentInitialRequestsWithRejectedProviderBothRecover() throws Exception {
        Transcript.directory(dir.resolve("transcript"));
        Path file = dir.resolve("config.properties");
        Files.writeString(file, MINIMAL + "llm_provider_only=google\n");
        Config config = Config.load(file);

        String providerError = """
                [{"error":{"code":400,"message":"Invalid JSON payload received. Unknown name \\"provider\\": Cannot find field.","status":"INVALID_ARGUMENT"}}]
                """;
        CountDownLatch initialWithProvider = new CountDownLatch(2);
        CountDownLatch firstRetried = new CountDownLatch(1);
        AtomicInteger initialCalls = new AtomicInteger();
        OpenAiCompatibleClient client = new OpenAiCompatibleClient(config, request -> {
            JsonNode body = mapper.readTree(bodyOf(request));
            if (body.has("provider")) {
                int order = initialCalls.incrementAndGet();
                initialWithProvider.countDown();
                try {
                    if (!initialWithProvider.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("Оба начальных запроса должны уйти с полем provider");
                    }
                    if (order == 2 && !firstRetried.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("Первый поток должен повторить запрос без provider");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                return new Reply(400, providerError, request, HttpHeaders.of(Map.of(), (a, b) -> true));
            }
            firstRetried.countDown();
            return new Reply(200, SUCCESS, request, HttpHeaders.of(Map.of(), (a, b) -> true));
        }, ignored -> {});

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ChatResponse> first = pool.submit(
                    () -> client.chat("system", List.of(Message.user("first")), null));
            Future<ChatResponse> second = pool.submit(
                    () -> client.chat("system", List.of(Message.user("second")), null));

            assertEquals("ok", first.get(10, TimeUnit.SECONDS).text());
            assertEquals("ok", second.get(10, TimeUnit.SECONDS).text());
        } finally {
            pool.shutdownNow();
        }
    }

    private List<String> models() {
        return bodies.stream().map(body -> body.path("model").asText()).toList();
    }

    private static String bodyOf(HttpRequest request) {
        var result = new CompletableFuture<String>();
        var bytes = new java.io.ByteArrayOutputStream();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            public void onNext(ByteBuffer buffer) {
                byte[] part = new byte[buffer.remaining()];
                buffer.get(part);
                bytes.writeBytes(part);
            }
            public void onError(Throwable error) { result.completeExceptionally(error); }
            public void onComplete() { result.complete(bytes.toString(StandardCharsets.UTF_8)); }
        });
        return result.join();
    }

    private record Reply(int statusCode, String body, HttpRequest request,
                         HttpHeaders headers) implements HttpResponse<String> {
        public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }
        public Optional<SSLSession> sslSession() { return Optional.empty(); }
        public URI uri() { return request.uri(); }
        public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }
}
