package example;

import io.avaje.jsonb.Json;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import web.CapturedStderr;
import web.JsonType;
import web.MokaServer;
import web.Response;
import web.Router;
import web.Routes;
import web.ServerConfig;

import static java.nio.charset.StandardCharsets.UTF_8;
import static web.Routes.post;

class DefaultJsonTest {
    @Json
    record Item(String name, int count) {
        Item {
            if (count < 0) throw new IllegalArgumentException("private validation detail");
        }
    }

    @Json
    record Order(boolean paid, Map<String, List<Item>> items, int[] ids, Item[] extras) {}

    @Json
    record Broken(String name) {
        Broken {
            if (name == null) throw new IllegalStateException("private bug");
            if (name.isEmpty()) throw new AssertionError("private assertion");
        }
    }

    @Json
    record Page<T>(List<T> items) {}

    enum Kind { HOME, OUT }

    @Json
    record Cell(String id, Kind kind, LocalDate day, Set<String> tags) {}

    record Unannotated(String name) {}

    private static final ServerConfig CONFIG = ServerConfig.defaults()
            .withHost("127.0.0.1").withPort(0).withShutdownGrace(Duration.ZERO);

    void testTypedJsonRoundTrip() throws Exception {
        Router router = Router.of(Routes.of(
                post("/order", req -> {
                    Order order = req.body(Order.class);
                    assert order.items().get("π").getFirst().name().equals("茶🌱\n\"\\");
                    assert order.extras()[0].count() == 2;
                    return Response.created(order);
                }),
                post("/list", req -> Response.ok(req.bodyList(Item.class).getFirst().count())),
                post("/map", req -> Response.ok(req.body(JsonType.mapOf(
                        JsonType.of(String.class), JsonType.listOf(Item.class))).get("x").getFirst().name()))
        ));
        try (MokaServer server = MokaServer.start(CONFIG, router); HttpClient client = HttpClient.newHttpClient()) {
            String item = "{\"name\":null,\"count\":2}";
            String body = "{\"items\":{\"π\":[{\"count\":1,\"name\":\"茶\\ud83c\\udf31\\n\\\"\\\\\"}]},"
                    + "\"ids\":[-1,0],\"extras\":[" + item + "],\"paid\":true}";
            String expected = "{\"paid\":true,\"items\":{\"π\":[{\"name\":\"茶🌱\\n\\\"\\\\\",\"count\":1}]},"
                    + "\"ids\":[-1,0],\"extras\":[" + item + "]}";
            assert send(client, server, "/order", " \n" + body + "\t", 201).equals(expected);
            assert send(client, server, "/list", "[" + item + "]", 200).equals("2");
            assert send(client, server, "/map", "{\"x\":[{\"name\":\"ok\",\"count\":1}]}", 200).equals("\"ok\"");
        }
    }

    void testEnumsDatesAndSets() throws Exception {
        Router router = Router.of(Routes.of(post("/cell", req -> Response.ok(req.body(Cell.class)))));
        try (MokaServer server = MokaServer.start(CONFIG, router); HttpClient client = HttpClient.newHttpClient()) {
            String cell = "{\"id\":\"a\",\"kind\":\"OUT\",\"day\":\"2026-12-24\",\"tags\":[\"x\"]}";
            assert send(client, server, "/cell", cell, 200).equals(cell);
            String unknownKind = send(client, server, "/cell", cell.replace("OUT", "NOPE"), 400);
            assert unknownKind.contains("Invalid value") && !unknownKind.contains("Kind") : unknownKind;
            send(client, server, "/cell", cell.replace("2026-12-24", "2026-13-01"), 400);
        }
    }

    void testUntypedObjectRead() {
        var codec = CONFIG.jsonCodec();
        var object = (Map<?, ?>) codec.read("{\"a\":[1,2.5,\"x\",null,true,{}]}".getBytes(UTF_8), JsonType.of(Object.class));
        var items = (List<?>) object.get("a");
        assert ((Number) items.get(0)).longValue() == 1 && ((Number) items.get(1)).doubleValue() == 2.5 : items;
        assert items.get(2).equals("x") && items.get(3) == null && items.get(4).equals(true) : items;
        assert items.get(5).equals(Map.of()) : items;
        assert codec.read("[]".getBytes(UTF_8), JsonType.of(Object.class)).equals(List.of());
    }

    void testBadInputIs400() throws Exception {
        Router router = Router.of(Routes.of(
                post("/item", req -> Response.ok(req.body(Item.class))),
                post("/order", req -> Response.ok(req.body(Order.class))),
                post("/object", req -> Response.ok(req.body(Object.class))),
                post("/boolean", req -> Response.ok(req.body(boolean.class))),
                post("/double", req -> Response.ok(req.body(double.class)))
        ));
        try (MokaServer server = MokaServer.start(CONFIG, router); HttpClient client = HttpClient.newHttpClient()) {
            for (String invalid : List.of("", "null", "[]", "{", "{\"count\":1,\"extra\":1}", "{\"count\":1,\"name\":5}",
                    "{\"count\":1,\"name\":\"\\u00gg\"}")) {
                send(client, server, "/item", invalid, 400);
            }
            for (String n : List.of("null", "true", "1.0", "01", "2147483648")) {
                send(client, server, "/item", "{\"count\":" + n + "}", 400);
            }
            send(client, server, "/order", "{\"paid\":\"true\"}", 400);
            byte[] malformed = "{\"count\":1,\"name\":\"x\"}".getBytes(UTF_8);
            malformed[malformed.length - 3] = (byte) 0xff;
            send(client, server, "/item", malformed, 400);
            String deep = send(client, server, "/object", "[".repeat(200_000) + "]".repeat(200_000), 400);
            assert deep.contains("JSON nesting too deep") : deep;
            send(client, server, "/boolean", "\"false\"", 400);
            assert send(client, server, "/double", "-1.25e+1", 200).equals("-12.5");
        }
    }

    void testConstructorValidationAndBugs() throws Exception {
        var failure = new AtomicReference<Throwable>();
        var config = CONFIG.withErrorPolicy((req, error) -> {
            failure.set(error);
            return CONFIG.errorPolicy().map(req, error);
        });
        Router router = Router.of(Routes.of(
                post("/item", req -> Response.ok(req.body(Item.class))),
                post("/broken", req -> Response.ok(req.body(Broken.class)))
        ));
        try (MokaServer server = MokaServer.start(config, router); HttpClient client = HttpClient.newHttpClient()) {
            String body = send(client, server, "/item", "{\"count\":-1}", 400);
            assert body.contains("Invalid JSON request body: Invalid value") : body;
            String printed = CapturedStderr.during(() -> {
                send(client, server, "/broken", "{}", 500);
                assert failure.get() instanceof IllegalStateException : failure.get();
                send(client, server, "/broken", "{\"name\":\"\"}", 500);
                assert failure.get() instanceof AssertionError : failure.get();
            });
            assert CapturedStderr.occurrences(printed, "IllegalStateException: private bug") == 1 : printed;
            assert CapturedStderr.occurrences(printed, "AssertionError: private assertion") == 1 : printed;
        }
    }

    void testGenericRecordRoundTrip() {
        var codec = CONFIG.jsonCodec();
        var page = new Page<>(List.of("one", "two"));
        assert new String(codec.write(page), UTF_8).equals("{\"items\":[\"one\",\"two\"]}");
        assert codec.read("{\"items\":[\"one\"]}".getBytes(UTF_8), JsonType.of(Page.class)).items().equals(List.of("one"));
    }

    void testSequentialListOutput() {
        var values = new LinkedList<>(List.of(1, 2, 3)) {
            @Override public Integer get(int index) {
                throw new AssertionError("Indexed access on a linked list");
            }
        };
        assert new String(CONFIG.jsonCodec().write(values), UTF_8).equals("[1,2,3]");
    }

    void testBadOutputIs500() throws Exception {
        List<Object> cycle = new ArrayList<>();
        cycle.add(cycle);
        var invalid = List.of(cycle, Map.of(1, "private"), "\ud800", new Unannotated("private"));
        Router router = Router.of(Routes.of(post("/bad", req -> Response.ok(invalid.get(req.body(int.class))))));
        try (MokaServer server = MokaServer.start(CONFIG, router); HttpClient client = HttpClient.newHttpClient()) {
            String printed = CapturedStderr.during(() -> {
                for (int i = 0; i < invalid.size(); i++) send(client, server, "/bad", Integer.toString(i), 500);
            });
            assert CapturedStderr.occurrences(printed, "CodecException: JSON nesting too deep") == 1 : printed;
            assert CapturedStderr.occurrences(printed, "CodecException: Cannot encode value") == 3 : printed;
            assert !printed.contains("StackOverflowError") : printed;
        }
    }

    private static String send(HttpClient client, MokaServer server, String path, String json, int status) throws Exception {
        return send(client, server, path, json.getBytes(UTF_8), status);
    }

    private static String send(HttpClient client, MokaServer server, String path, byte[] bytes, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString(UTF_8));
        String body = response.body();
        assert response.statusCode() == status : new String(bytes, UTF_8) + " -> " + body;
        assert response.headers().firstValue("Content-Type").orElseThrow().equals(Response.JSON_CONTENT_TYPE);
        if (status >= 400) {
            assert body.contains("\"status\":" + status) : body;
            assert !body.contains("private") && !body.contains("Item") && !body.contains("Exception") : body;
        }
        return body;
    }
}
