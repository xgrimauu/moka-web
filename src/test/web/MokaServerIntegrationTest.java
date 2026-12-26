package web;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static web.Routes.get;
import static web.Routes.head;
import static web.Routes.post;

class MokaServerIntegrationTest {

    record EchoItem(String value) {
    }

    record UnserializableError(String reason) {
    }

    // Minimal zero-dependency JsonCodec for integration tests.
    static final class TestJsonCodec implements JsonCodec {
        @Override
        public byte[] write(Object value) {
            if (value instanceof EchoItem item) {
                return ("{\"value\":\"" + item.value() + "\"}").getBytes(StandardCharsets.UTF_8);
            }
            if (value instanceof List<?> list) {
                StringBuilder builder = new StringBuilder("[");
                for (int index = 0; index < list.size(); index++) {
                    if (index > 0) {
                        builder.append(',');
                    }
                    builder.append('"').append(list.get(index)).append('"');
                }
                builder.append(']');
                return builder.toString().getBytes(StandardCharsets.UTF_8);
            }
            throw new JsonCodec.CodecException("Unsupported test type: " + value.getClass().getName());
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T read(byte[] body, JsonType<T> type) {
            String raw = new String(body, StandardCharsets.UTF_8).trim();
            if (type instanceof JsonType.OfClass<?> ofClass && ofClass.type() == EchoItem.class) {
                if (!raw.startsWith("{\"value\":\"") || !raw.endsWith("\"}")) {
                    throw new JsonCodec.CodecException("Malformed EchoItem JSON");
                }
                String extracted = raw.substring("{\"value\":\"".length(), raw.length() - "\"}".length());
                return (T) new EchoItem(extracted);
            }
            if (type instanceof JsonType.OfList<?> ofList
                    && ofList.elementType() instanceof JsonType.OfClass<?> elementClass
                    && elementClass.type() == String.class) {
                if (!raw.startsWith("[") || !raw.endsWith("]")) {
                    throw new JsonCodec.CodecException("Malformed JSON array");
                }
                String inner = raw.substring(1, raw.length() - 1).trim();
                if (inner.isEmpty()) {
                    return (T) List.of();
                }
                List<String> items = new ArrayList<>();
                for (String token : inner.split(",")) {
                    String trimmed = token.trim();
                    if (!trimmed.startsWith("\"") || !trimmed.endsWith("\"")) {
                        throw new JsonCodec.CodecException("Malformed string element");
                    }
                    items.add(trimmed.substring(1, trimmed.length() - 1));
                }
                return (T) items;
            }
            throw new JsonCodec.CodecException("Unsupported read type: " + type);
        }
    }

    static final class CountingJsonCodec implements JsonCodec {
        final AtomicInteger writes = new AtomicInteger();
        private final JsonCodec delegate = new TestJsonCodec();

        @Override
        public byte[] write(Object value) {
            writes.incrementAndGet();
            return delegate.write(value);
        }

        @Override
        public <T> T read(byte[] body, JsonType<T> type) {
            return delegate.read(body, type);
        }
    }

    private static int getStatus(HttpClient client, MokaServer server, String path) throws Exception {
        URI uri = URI.create("http://127.0.0.1:" + server.port() + path);
        return client.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofString())
                .statusCode();
    }

    void testUnwritableBodyIs500OnTheSocketAndIsEncodedOnce() throws Exception {
        Router router = Router.of(Routes.of(
                get("/item", request -> Response.ok(new EchoItem("one"))),
                get("/unwritable", request -> Response.ok(new UnserializableError("primary")))
        ));
        CountingJsonCodec codec = new CountingJsonCodec();
        HttpApp app = HttpApp.of(
                ServerConfig.defaults(codec)
                        .withHost("127.0.0.1")
                        .withPort(0)
                        .withShutdownGrace(Duration.ofSeconds(1)),
                router);

        try (MokaServer server = MokaServer.start(app);
             HttpClient client = HttpClient.newHttpClient()) {
            assert getStatus(client, server, "/item") == 200;
            assert codec.writes.get() == 1;

            String printed = CapturedStderr.during(() -> {
                assert getStatus(client, server, "/unwritable") == 500;
            });
            assert codec.writes.get() == 2;
            assert CapturedStderr.occurrences(printed, "CodecException: Unsupported test type") == 1 : printed;
        }
    }

    void testServerErrorPrintsItsCauseOnceAndClientErrorPrintsNothing() throws Exception {
        Router router = Router.of(Routes.of(
                get("/boom", request -> {
                    throw new IllegalStateException("handler-failure-marker");
                }),
                get("/unwritable", request -> Response.ok(new UnserializableError("primary"))),
                get("/bad", request -> {
                    throw new BadRequestException("bad-request-marker");
                })
        ));
        ServerConfig config = ServerConfig.defaults(new TestJsonCodec())
                .withHost("127.0.0.1")
                .withPort(0)
                .withShutdownGrace(Duration.ofSeconds(1));
        ErrorPolicy throwingPolicy = (request, error) -> {
            throw new IllegalArgumentException("policy-failure-marker");
        };

        try (MokaServer server = MokaServer.start(config, router);
             HttpClient client = HttpClient.newHttpClient()) {
            String printedForClientErrors = CapturedStderr.during(() -> {
                assert getStatus(client, server, "/bad") == 400;
                assert HttpApp.of(config, router).handle(Request.get("/bad")).status() == 400;
            });
            assert printedForClientErrors.isEmpty() : printedForClientErrors;

            String printedOnSocket = CapturedStderr.during(() -> {
                assert getStatus(client, server, "/boom") == 500;
                assert getStatus(client, server, "/unwritable") == 500;
            });
            assert CapturedStderr.occurrences(printedOnSocket, "IllegalStateException: handler-failure-marker") == 1
                    : printedOnSocket;
            assert CapturedStderr.occurrences(printedOnSocket, "CodecException: Unsupported test type") == 1
                    : printedOnSocket;

            String printedInMemory = CapturedStderr.during(() -> {
                assert HttpApp.of(config, router).handle(Request.get("/boom")).status() == 500;
                assert HttpApp.of(config.withErrorPolicy(throwingPolicy), router)
                        .handle(Request.get("/bad")).status() == 500;
            });
            assert CapturedStderr.occurrences(printedInMemory, "IllegalStateException: handler-failure-marker") == 1
                    : printedInMemory;
            assert CapturedStderr.occurrences(printedInMemory, "BadRequestException: bad-request-marker") == 1
                    : printedInMemory;
            assert CapturedStderr.occurrences(printedInMemory, "IllegalArgumentException: policy-failure-marker") == 1
                    : printedInMemory;
        }
    }

    void testClientDroppingMidUploadPrintsNothing() throws Exception {
        Router router = Router.of(Routes.of(post("/upload", request -> Response.ok(request.bodyText()))));
        ServerConfig config = ServerConfig.defaults(new TestJsonCodec())
                .withHost("127.0.0.1")
                .withPort(0)
                .withShutdownGrace(Duration.ofSeconds(1));

        try (MokaServer server = MokaServer.start(config, router)) {
            String printed = CapturedStderr.during(() -> {
                try (Socket socket = new Socket("127.0.0.1", server.port())) {
                    OutputStream out = socket.getOutputStream();
                    out.write("POST /upload HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 30\r\n\r\n12345678"
                            .getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    socket.shutdownOutput();
                    socket.getInputStream().readAllBytes();
                }
            });
            assert printed.isEmpty() : printed;
        }
    }

    void testRawJsonModeWithoutAnyJsonCodec() throws Exception {
        Router router = Router.of(Routes.of(
                get("/api/v1/geo/locations", request -> {
                    String dealerId = request.header("X-Dealer-Id").required();
                    return Response.rawJson(200, "{\"dealerId\":\"" + dealerId + "\"}");
                }),
                head("/api/v1/geo/locations", request -> Response.rawJson(200, "{\"dealerId\":\"head\"}"))
        ));

        ServerConfig config = ServerConfig.defaults()
                .withJsonCodec(null)
                .withHost("127.0.0.1")
                .withPort(0);

        try (MokaServer server = MokaServer.start(config, router);
             HttpClient client = HttpClient.newHttpClient()) {
            URI base = URI.create("http://127.0.0.1:" + server.port());

            HttpResponse<String> ok = client.send(
                    HttpRequest.newBuilder(base.resolve("/api/v1/geo/locations"))
                            .header("X-Dealer-Id", "dealer-7")
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assert ok.statusCode() == 200;
            assert ok.body().equals("{\"dealerId\":\"dealer-7\"}");

            // Missing required header still renders valid JSON error with zero JsonCodec.
            HttpResponse<String> badRequest = client.send(
                    HttpRequest.newBuilder(base.resolve("/api/v1/geo/locations")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assert badRequest.statusCode() == 400;
            assert badRequest.body().contains("\"status\":400");

            // Unknown path renders valid JSON 404 with zero JsonCodec.
            HttpResponse<String> notFound = client.send(
                    HttpRequest.newBuilder(base.resolve("/nope")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assert notFound.statusCode() == 404;
            assert notFound.body().contains("\"status\":404");

            // HEAD returns 200 with empty body.
            HttpResponse<String> headResponse = client.send(
                    HttpRequest.newBuilder(base.resolve("/api/v1/geo/locations"))
                            .method("HEAD", HttpRequest.BodyPublishers.noBody())
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assert headResponse.statusCode() == 200;
            assert headResponse.body().isEmpty();
        }
    }

    void testEndToEndJsonBodyLimitsWebhooksAndConcurrency() throws Exception {
        Router router = Router.of(Routes.of(
                post("/echo", request -> Response.accepted(request.body(EchoItem.class))),
                post("/tags", request -> Response.ok(request.bodyList(String.class))),
                post("/webhook", request -> {
                    if (request.hasContentType("text/plain")) {
                        return Response.text(200, "plain:" + request.bodyText());
                    }
                    return Response.ok(request.body(EchoItem.class));
                }),
                get("/items/{id}", request -> {
                    String id = request.pathParam("id");
                    Optional<EchoItem> found = "missing".equals(id) ? Optional.empty() : Optional.of(new EchoItem(id));
                    return Response.okOrNotFound(found);
                })
        ));

        ServerConfig config = ServerConfig.defaults(new TestJsonCodec())
                .withHost("127.0.0.1")
                .withPort(0)
                .withMaxBodyBytes(64);

        try (MokaServer server = MokaServer.start(config, router);
             HttpClient client = HttpClient.newHttpClient()) {
            URI base = URI.create("http://127.0.0.1:" + server.port());

            // 202 JSON POST
            HttpResponse<String> echo = client.send(
                    HttpRequest.newBuilder(base.resolve("/echo"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"value\":\"hello\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assert echo.statusCode() == 202;
            assert echo.body().equals("{\"value\":\"hello\"}");

            // Invalid JSON -> 400
            HttpResponse<String> malformed = client.send(
                    HttpRequest.newBuilder(base.resolve("/echo"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("not-json"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assert malformed.statusCode() == 400;

            // Generic List<String> body
            HttpResponse<String> tags = client.send(
                    HttpRequest.newBuilder(base.resolve("/tags"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("[\"a\",\"b\"]"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assert tags.statusCode() == 200;
            assert tags.body().equals("[\"a\",\"b\"]");

            // text/plain webhook branching
            HttpResponse<String> webhook = client.send(
                    HttpRequest.newBuilder(base.resolve("/webhook"))
                            .header("Content-Type", "text/plain; charset=utf-8")
                            .POST(HttpRequest.BodyPublishers.ofString("raw-hook"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assert webhook.statusCode() == 200;
            assert webhook.body().equals("plain:raw-hook");

            // Oversized body -> 413 Payload Too Large
            String oversized = "x".repeat(200);
            HttpResponse<String> tooLarge = client.send(
                    HttpRequest.newBuilder(base.resolve("/echo"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(oversized))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assert tooLarge.statusCode() == 413;

            // Malformed query encoding over raw TCP -> 400
            try (Socket socket = new Socket("127.0.0.1", server.port())) {
                OutputStream out = socket.getOutputStream();
                out.write("GET /items/ok?q=%ZZ HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                InputStream in = socket.getInputStream();
                String rawResponse = new String(in.readAllBytes(), StandardCharsets.US_ASCII);
                assert rawResponse.startsWith("HTTP/1.1 400");
            }

            // Optional -> 200 and 404, plus literal '+' preservation
            HttpResponse<String> plusItem = client.send(
                    HttpRequest.newBuilder(base.resolve("/items/a+b")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assert plusItem.statusCode() == 200;
            assert plusItem.body().equals("{\"value\":\"a+b\"}");

            HttpResponse<String> missingItem = client.send(
                    HttpRequest.newBuilder(base.resolve("/items/missing")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assert missingItem.statusCode() == 404;
            assert missingItem.body().isEmpty();

            // 50 concurrent requests on virtual threads
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<Integer>> futures = new ArrayList<>();
                for (int index = 0; index < 50; index++) {
                    String itemId = "item-" + index;
                    futures.add(pool.submit(() -> {
                        HttpResponse<String> res = client.send(
                                HttpRequest.newBuilder(base.resolve("/items/" + itemId)).GET().build(),
                                HttpResponse.BodyHandlers.ofString());
                        assert res.body().equals("{\"value\":\"" + itemId + "\"}");
                        return res.statusCode();
                    }));
                }
                for (Future<Integer> future : futures) {
                    assert future.get() == 200;
                }
            }
        }
    }

    void testHeadOnGetRouteSendsHeadersWithoutBodyAndKeepsConnection() throws Exception {
        Router router = Router.of(Routes.of(
                get("/page", request -> Response.text(200, "hello")
                        .withHeader("X-Method", request.method().name()))
                        .with((request, next) -> next.handle(request).withHeader("X-Route", "yes")),
                get("/missing", request -> Response.okOrNotFound(Optional.empty())),
                get("/empty", request -> Response.noContent())
        ));

        ServerConfig config = ServerConfig.defaults()
                .withHost("127.0.0.1")
                .withPort(0)
                .withShutdownGrace(Duration.ofSeconds(1));

        try (MokaServer server = MokaServer.start(config, router);
             Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();

            out.write("HEAD /page HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String headResponse = readHeaderBlock(in).toLowerCase(Locale.ROOT);
            assert headResponse.startsWith("http/1.1 200");
            assert headResponse.contains("\r\ncontent-length: 5\r\n");
            assert headResponse.contains("\r\nx-method: head\r\n");
            assert headResponse.contains("\r\nx-route: yes\r\n");
            assert !headResponse.contains("transfer-encoding");

            out.write("HEAD /missing HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String emptyNotFound = readHeaderBlock(in).toLowerCase(Locale.ROOT);
            assert emptyNotFound.startsWith("http/1.1 404");
            assert emptyNotFound.contains("\r\ncontent-length: 0\r\n");

            out.write("HEAD /empty HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String noContent = readHeaderBlock(in).toLowerCase(Locale.ROOT);
            assert noContent.startsWith("http/1.1 204");
            assert !noContent.contains("content-length");

            out.write("GET /page HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String getResponse = new String(in.readAllBytes(), StandardCharsets.US_ASCII);
            assert getResponse.startsWith("HTTP/1.1 200");
            assert getResponse.endsWith("\r\n\r\nhello");
        }
    }

    private static String readHeaderBlock(InputStream in) throws Exception {
        StringBuilder header = new StringBuilder();
        while (header.length() < 4 || !header.substring(header.length() - 4).equals("\r\n\r\n")) {
            int next = in.read();
            assert next >= 0;
            header.append((char) next);
        }
        return header.toString();
    }

    void testFallbackSerializationFailureReturns500Status() throws Exception {
        ErrorPolicy failingFallbackPolicy = (request, error) -> switch (error) {
            case JsonCodec.CodecException ignored -> Response.json(400, new UnserializableError("bad-fallback"));
            default -> null;
        };

        Router router = Router.of(Routes.of(
                get("/bad-serialize", request -> Response.ok(new UnserializableError("primary"))),
                post("/upload", request -> Response.ok(request.body(EchoItem.class)))
        ));

        ServerConfig config = ServerConfig.defaults().withJsonCodec(new TestJsonCodec())
                .withHost("127.0.0.1")
                .withPort(0)
                .withMaxBodyBytes(32)
                .withErrorPolicy(failingFallbackPolicy);

        try (MokaServer server = MokaServer.start(config, router);
             HttpClient client = HttpClient.newHttpClient()) {
            URI base = URI.create("http://127.0.0.1:" + server.port());

            // Fallback serialization error must return status 500 matching the 500 JSON payload.
            String printed = CapturedStderr.during(() -> {
                HttpResponse<String> failedFallback = client.send(
                        HttpRequest.newBuilder(base.resolve("/bad-serialize")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assert failedFallback.statusCode() == 500;
                assert failedFallback.body().contains("\"status\":500");
            });
            assert CapturedStderr.occurrences(printed, "CodecException: Unsupported test type") == 1 : printed;

            // Custom policy returning null still preserves 413 for oversized payloads.
            HttpResponse<String> tooLarge = client.send(
                    HttpRequest.newBuilder(base.resolve("/upload"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("x".repeat(100)))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assert tooLarge.statusCode() == 413;
        }
    }

    void testStopReturnsAtOnceAfterAnsweredRequests() throws Exception {
        MokaServer keptAlive = startSleepingServer(ServerConfig.DEFAULT_SHUTDOWN_GRACE, 0, new CountDownLatch(1));
        try (HttpClient client = HttpClient.newHttpClient()) {
            assert client.send(sleepRequest(keptAlive), HttpResponse.BodyHandlers.ofString()).statusCode() == 200;
            assert millisToStop(keptAlive) < 1000;
        }

        MokaServer clientGone = startSleepingServer(ServerConfig.DEFAULT_SHUTDOWN_GRACE, 0, new CountDownLatch(1));
        try (HttpClient client = HttpClient.newHttpClient()) {
            assert client.send(sleepRequest(clientGone), HttpResponse.BodyHandlers.ofString()).statusCode() == 200;
        }
        assert millisToStop(clientGone) < 1000;
    }

    void testStopLetsARunningRequestFinish() throws Exception {
        CountDownLatch handlerStarted = new CountDownLatch(1);
        MokaServer server = startSleepingServer(ServerConfig.DEFAULT_SHUTDOWN_GRACE, 300, handlerStarted);
        try (HttpClient client = HttpClient.newHttpClient()) {
            CompletableFuture<HttpResponse<String>> running =
                    client.sendAsync(sleepRequest(server), HttpResponse.BodyHandlers.ofString());
            assert handlerStarted.await(5, TimeUnit.SECONDS);

            assert millisToStop(server) < 3000;
            HttpResponse<String> response = running.join();
            assert response.statusCode() == 200;
            assert response.body().equals("slept 300 ms");
        }
    }

    void testStopClosesARequestThatOutlivesTheGrace() throws Exception {
        CountDownLatch handlerStarted = new CountDownLatch(1);
        MokaServer server = startSleepingServer(Duration.ofMillis(200), 3000, handlerStarted);
        try (HttpClient client = HttpClient.newHttpClient()) {
            CompletableFuture<HttpResponse<String>> running =
                    client.sendAsync(sleepRequest(server), HttpResponse.BodyHandlers.ofString());
            assert handlerStarted.await(5, TimeUnit.SECONDS);

            long stopMillis = millisToStop(server);
            assert stopMillis >= 200 && stopMillis < 1500;
            try {
                running.join();
                assert false : "a request cut off by stop() must not get a response";
            } catch (CompletionException expected) {
                assert expected.getCause() instanceof IOException;
            }
        }
    }

    void testStopKeepsTheCallersInterrupt() throws Exception {
        MokaServer idle = startSleepingServer(ServerConfig.DEFAULT_SHUTDOWN_GRACE, 0, new CountDownLatch(1));
        Thread.currentThread().interrupt();
        idle.stop();
        assert Thread.interrupted();

        CountDownLatch handlerStarted = new CountDownLatch(1);
        MokaServer busy = startSleepingServer(ServerConfig.DEFAULT_SHUTDOWN_GRACE, 3000, handlerStarted);
        try (HttpClient client = HttpClient.newHttpClient()) {
            client.sendAsync(sleepRequest(busy), HttpResponse.BodyHandlers.ofString());
            assert handlerStarted.await(5, TimeUnit.SECONDS);
            Thread stopper = Thread.currentThread();
            Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ignored) {
                }
                stopper.interrupt();
            });

            long stopMillis = millisToStop(busy);
            assert Thread.interrupted();
            assert stopMillis < 1500;
        }
    }

    private static MokaServer startSleepingServer(Duration shutdownGrace, long sleepMillis, CountDownLatch handlerStarted)
            throws Exception {
        ServerConfig config = ServerConfig.defaults()
                .withHost("127.0.0.1")
                .withPort(0)
                .withShutdownGrace(shutdownGrace);
        return MokaServer.start(config, Router.of(Routes.of(get("/sleep", request -> {
            handlerStarted.countDown();
            try {
                Thread.sleep(sleepMillis);
                return Response.text(200, "slept " + sleepMillis + " ms");
            } catch (InterruptedException interrupted) {
                return Response.text(503, "interrupted");
            }
        }))));
    }

    private static HttpRequest sleepRequest(MokaServer server) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/sleep")).build();
    }

    private static long millisToStop(MokaServer server) {
        long startNanos = System.nanoTime();
        server.stop();
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }
}
