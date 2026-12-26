package web;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static web.Routes.get;
import static web.Routes.head;

class MokaServerGzipTest {

    private static final List<String> LARGE_LIST = largeList();
    private static final byte[] PRE_GZIPPED = gzip("{\"already\":\"compressed\"}".repeat(100));
    private static final byte[] PNG_BYTES = new byte[4096];

    private static final Router ROUTER = Router.of(Routes.of(
            get("/large", request -> Response.ok(LARGE_LIST)),
            head("/large", request -> Response.ok(LARGE_LIST)),
            get("/small", request -> Response.ok(List.of("a"))),
            get("/pre-encoded", request -> Response.bytes(200, "application/json", PRE_GZIPPED)
                    .withHeader("Content-Encoding", "gzip")),
            get("/image", request -> Response.bytes(200, "image/png", PNG_BYTES))
    ));

    private static List<String> largeList() {
        List<String> items = new ArrayList<>();
        for (int index = 0; index < 500; index++) {
            items.add("item-" + index);
        }
        return List.copyOf(items);
    }

    private static ServerConfig config() {
        return ServerConfig.defaults(new MokaServerIntegrationTest.TestJsonCodec())
                .withHost("127.0.0.1")
                .withPort(0)
                .withShutdownGrace(Duration.ZERO);
    }

    private static byte[] gzip(String text) {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzipStream = new GZIPOutputStream(compressed)) {
            gzipStream.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return compressed.toByteArray();
    }

    private static byte[] gunzip(byte[] compressed) throws IOException {
        try (GZIPInputStream gzipStream = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            return gzipStream.readAllBytes();
        }
    }

    private static HttpResponse<byte[]> send(
            HttpClient client, MokaServer server, String method, String path, String acceptEncoding) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (acceptEncoding != null) {
            builder.header("Accept-Encoding", acceptEncoding);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static String header(HttpResponse<byte[]> response, String name) {
        return response.headers().firstValue(name).orElse(null);
    }

    private static void assertIdentity(HttpResponse<byte[]> response, byte[] expectedBody, String expectedVary) {
        assert response.statusCode() == 200;
        assert header(response, "Content-Encoding") == null;
        assert Arrays.equals(response.body(), expectedBody);
        assert response.headers().allValues("Vary").equals(expectedVary == null ? List.of() : List.of(expectedVary))
                : response.headers().allValues("Vary");
    }

    void testLargeJsonIsGzippedWhenTheRequestAcceptsGzip() throws Exception {
        try (MokaServer server = MokaServer.start(config().withGzip(1024), ROUTER);
             HttpClient client = HttpClient.newHttpClient()) {
            byte[] identityBody = send(client, server, "GET", "/large", null).body();
            HttpResponse<byte[]> compressed = send(client, server, "GET", "/large", "deflate, gzip, br");

            assert compressed.statusCode() == 200;
            assert "gzip".equals(header(compressed, "Content-Encoding"));
            assert "Accept-Encoding".equals(header(compressed, "Vary"));
            assert header(compressed, "Content-Type").startsWith("application/json");
            assert Long.parseLong(header(compressed, "Content-Length")) == compressed.body().length;
            assert compressed.body().length < identityBody.length / 2;
            assert Arrays.equals(gunzip(compressed.body()), identityBody);
        }
    }

    void testIdentityWhenTheRequestDoesNotAskRefusesGzipOrTheBodyIsBelowTheThreshold() throws Exception {
        try (MokaServer server = MokaServer.start(config().withGzip(1024), ROUTER);
             HttpClient client = HttpClient.newHttpClient()) {
            byte[] largeJson = new MokaServerIntegrationTest.TestJsonCodec().write(LARGE_LIST);

            assertIdentity(send(client, server, "GET", "/large", null), largeJson, "Accept-Encoding");
            assertIdentity(send(client, server, "GET", "/large", "gzip;q=0, br"), largeJson, "Accept-Encoding");
            assertIdentity(send(client, server, "GET", "/large", "identity"), largeJson, "Accept-Encoding");
            assertIdentity(send(client, server, "GET", "/small", "gzip"), "[\"a\"]".getBytes(StandardCharsets.UTF_8),
                    null);
        }
    }

    void testGzipIsOffByDefault() throws Exception {
        try (MokaServer server = MokaServer.start(config(), ROUTER);
             HttpClient client = HttpClient.newHttpClient()) {
            assertIdentity(send(client, server, "GET", "/large", "gzip"),
                    new MokaServerIntegrationTest.TestJsonCodec().write(LARGE_LIST), null);
        }
    }

    void testAlreadyEncodedAndBinaryResponsesAreUntouched() throws Exception {
        try (MokaServer server = MokaServer.start(config().withGzip(1024), ROUTER);
             HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<byte[]> preEncoded = send(client, server, "GET", "/pre-encoded", "gzip");
            assert "gzip".equals(header(preEncoded, "Content-Encoding"));
            assert preEncoded.headers().allValues("Vary").isEmpty();
            assert Arrays.equals(preEncoded.body(), PRE_GZIPPED);

            assertIdentity(send(client, server, "GET", "/image", "gzip"), PNG_BYTES, null);
        }
    }

    void testHeadReportsTheSameEncodingHeadersAsGetWithoutABody() throws Exception {
        try (MokaServer server = MokaServer.start(config().withGzip(1024), ROUTER);
             HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<byte[]> getResponse = send(client, server, "GET", "/large", "gzip");
            HttpResponse<byte[]> headResponse = send(client, server, "HEAD", "/large", "gzip");

            assert headResponse.statusCode() == 200;
            assert headResponse.body().length == 0;
            assert "gzip".equals(header(headResponse, "Content-Encoding"));
            assert "Accept-Encoding".equals(header(headResponse, "Vary"));
            assert header(headResponse, "Content-Length").equals(header(getResponse, "Content-Length"));
        }
    }

    void testHandleReturnsTheRecordWithGzipOn() {
        Response response = HttpApp.of(config().withGzip(1), ROUTER).handle(Request.get("/large"));

        assert response instanceof Response.Json json && json.body().equals(LARGE_LIST);
        assert response.headers().isEmpty();
    }

    void testWithGzipRejectsAThresholdBelowOneByte() {
        try {
            ServerConfig.defaults().withGzip(0);
            assert false : "withGzip(0) must be rejected";
        } catch (IllegalArgumentException expected) {
            assert expected.getMessage().contains("gzipMinBytes");
        }
    }
}
