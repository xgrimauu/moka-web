package web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;

public final class MokaServer implements AutoCloseable {

    public static final class PayloadTooLargeException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final long maxBodyBytes;

        public PayloadTooLargeException(long maxBodyBytes) {
            super("Request body exceeds maximum size of " + maxBodyBytes + " bytes");
            this.maxBodyBytes = maxBodyBytes;
        }

        public long maxBodyBytes() {
            return maxBodyBytes;
        }
    }

    private static final int READ_BUFFER_SIZE = 8192;
    private static final int ANY_PORT_BIND_ATTEMPTS = 10;
    private static final InetSocketAddress LOOPBACK_ANY_PORT = new InetSocketAddress("127.0.0.1", 0);
    private static final Pattern ZERO_QUALITY = Pattern.compile("[qQ]=0(\\.0{0,3})?");

    private final HttpApp app;
    private final HttpServer httpServer;
    private final ExecutorService requestExecutor;
    private final AtomicBoolean stopped = new AtomicBoolean(false);

    private MokaServer(HttpApp app, HttpServer httpServer, ExecutorService requestExecutor) {
        this.app = app;
        this.httpServer = httpServer;
        this.requestExecutor = requestExecutor;
    }

    public static MokaServer start(ServerConfig config, Router router) throws IOException {
        return start(HttpApp.of(config, router));
    }

    public static MokaServer start(HttpApp app) throws IOException {
        Objects.requireNonNull(app, "app must not be null");
        ServerConfig config = app.config();
        HttpServer httpServer = bind(new InetSocketAddress(config.host(), config.port()), config.backlog());
        ExecutorService requestExecutor = Executors.newVirtualThreadPerTaskExecutor();
        MokaServer server = new MokaServer(app, httpServer, requestExecutor);
        httpServer.setExecutor(requestExecutor);
        httpServer.createContext("/", server::handleExchange);
        httpServer.start();
        return server;
    }

    private static HttpServer bind(InetSocketAddress address, int backlog) throws IOException {
        if (address.getPort() != 0 || address.isUnresolved() || !address.getAddress().isAnyLocalAddress()) {
            return HttpServer.create(address, backlog);
        }
        InetAddress anyAddress = address.getAddress();
        BindException lastRefusal = null;
        for (int attempt = 0; attempt < ANY_PORT_BIND_ATTEMPTS; attempt++) {
            try (Socket loopbackClaim = new Socket()) {
                loopbackClaim.setReuseAddress(true);
                try {
                    loopbackClaim.bind(LOOPBACK_ANY_PORT);
                } catch (IOException noLoopback) {
                    return HttpServer.create(address, backlog);
                }
                InetSocketAddress candidate = new InetSocketAddress(anyAddress, loopbackClaim.getLocalPort());
                try (ServerSocket anyAddressProbe = new ServerSocket()) {
                    anyAddressProbe.bind(candidate);
                } catch (BindException refusal) {
                    lastRefusal = refusal;
                    continue;
                }
                return HttpServer.create(candidate, backlog);
            }
        }
        throw new IOException("No port free on both " + anyAddress.getHostAddress() + " and 127.0.0.1 after "
                + ANY_PORT_BIND_ATTEMPTS + " attempts", lastRefusal);
    }

    public int port() {
        return httpServer.getAddress().getPort();
    }

    public void stop() {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }
        requestExecutor.shutdown();
        boolean callerInterrupted;
        try {
            requestExecutor.awaitTermination(
                    TimeUnit.NANOSECONDS.convert(app.config().shutdownGrace()), TimeUnit.NANOSECONDS);
            callerInterrupted = Thread.interrupted();
        } catch (InterruptedException interrupted) {
            callerInterrupted = true;
        }
        httpServer.stop(0);
        requestExecutor.shutdownNow();
        if (callerInterrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        stop();
    }

    private void handleExchange(HttpExchange exchange) {
        try {
            HttpMethod method = HttpMethod.parseOrNull(exchange.getRequestMethod());
            if (method == null) {
                Response.ErrorBody notImplemented = new Response.ErrorBody(
                        501, "Not Implemented", "Unsupported HTTP method: " + exchange.getRequestMethod());
                sendHeadersAndBody(
                        exchange, 501, Headers.EMPTY, Response.JSON_CONTENT_TYPE, notImplemented.toJsonBytes(), false);
                return;
            }

            String rawPath = exchange.getRequestURI().getRawPath();
            String rawQuery = exchange.getRequestURI().getRawQuery();
            Headers requestHeaders = Headers.of(exchange.getRequestHeaders());

            HttpApp.Encoded encoded;
            try {
                Map<String, List<String>> queryParams = Request.parseQuery(rawQuery);
                byte[] bodyBytes = readBoundedBody(exchange, requestHeaders, app.config().maxBodyBytes());
                encoded = app.respond(Request.fromExchange(
                        method, rawPath, queryParams, requestHeaders, bodyBytes, app.config().jsonCodec()));
            } catch (RuntimeException | Error intakeError) {
                Request partialRequest = Request.fromExchange(
                        method, rawPath, Map.of(), requestHeaders, Request.EMPTY_BYTES, null);
                encoded = app.respondToError(partialRequest, intakeError);
            }
            writeResponse(exchange, encoded, method == HttpMethod.HEAD);
        } catch (IOException ignored) {
            // Client disconnected before response finished.
        } finally {
            exchange.close();
        }
    }

    private void writeResponse(HttpExchange exchange, HttpApp.Encoded encoded, boolean headOnly) throws IOException {
        Response response = encoded.response();
        byte[] payloadBytes;
        String contentType;

        switch (response) {
            case Response.Empty empty -> {
                payloadBytes = null;
                contentType = null;
            }
            case Response.Bytes bytesResponse -> {
                payloadBytes = bytesResponse.internalBytes();
                contentType = bytesResponse.contentType();
            }
            case Response.Text textResponse -> {
                payloadBytes = textResponse.body().getBytes(StandardCharsets.UTF_8);
                contentType = textResponse.contentType();
            }
            case Response.Json json -> {
                payloadBytes = encoded.jsonBytes();
                contentType = Response.JSON_CONTENT_TYPE;
            }
        }

        Headers headers = response.headers();
        OptionalInt gzipMinBytes = app.config().gzipMinBytes();
        if (gzipMinBytes.isPresent()
                && payloadBytes != null
                && payloadBytes.length >= gzipMinBytes.getAsInt()
                && !headers.contains("Content-Encoding")
                && isTextMediaType(headers.first("Content-Type").orElse(contentType))) {
            if (!variesOnAcceptEncoding(headers)) {
                headers = headers.add("Vary", "Accept-Encoding");
            }
            if (acceptsGzip(exchange.getRequestHeaders().getOrDefault("Accept-Encoding", List.of()))) {
                payloadBytes = gzip(payloadBytes);
                headers = headers.with("Content-Encoding", "gzip");
            }
        }

        sendHeadersAndBody(exchange, response.status(), headers, contentType, payloadBytes, headOnly);
    }

    private static boolean isTextMediaType(String contentType) {
        String mediaType = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        return mediaType.startsWith("text/") || mediaType.equals("application/json") || mediaType.endsWith("+json");
    }

    private static boolean variesOnAcceptEncoding(Headers headers) {
        for (String headerValue : headers.values("Vary")) {
            for (String fieldName : headerValue.split(",", -1)) {
                String trimmed = fieldName.trim();
                if (trimmed.equals("*") || trimmed.equalsIgnoreCase("Accept-Encoding")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean acceptsGzip(List<String> acceptEncodingValues) {
        for (String headerValue : acceptEncodingValues) {
            for (String coding : headerValue.split(",", -1)) {
                String[] nameAndParameters = coding.split(";", -1);
                if (nameAndParameters[0].trim().equalsIgnoreCase("gzip")) {
                    for (int index = 1; index < nameAndParameters.length; index++) {
                        if (ZERO_QUALITY.matcher(nameAndParameters[index].trim()).matches()) {
                            return false;
                        }
                    }
                    return true;
                }
            }
        }
        return false;
    }

    private static byte[] gzip(byte[] payloadBytes) throws IOException {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream(payloadBytes.length / 4);
        try (GZIPOutputStream gzipStream = new GZIPOutputStream(compressed)) {
            gzipStream.write(payloadBytes);
        }
        return compressed.toByteArray();
    }

    private static void sendHeadersAndBody(
            HttpExchange exchange,
            int status,
            Headers headers,
            String defaultContentType,
            byte[] payloadBytes,
            boolean headOnly) throws IOException {
        var responseHeaders = exchange.getResponseHeaders();
        headers.forEach((name, values) -> {
            for (String value : values) {
                responseHeaders.add(name, value);
            }
        });
        if (defaultContentType != null && !headers.contains("Content-Type")) {
            responseHeaders.set("Content-Type", defaultContentType);
        }
        if (payloadBytes == null || payloadBytes.length == 0) {
            if (headOnly && status >= 200 && status != 204 && status != 304) {
                responseHeaders.set("Content-Length", "0");
            }
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        if (headOnly) {
            responseHeaders.set("Content-Length", String.valueOf(payloadBytes.length));
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, payloadBytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(payloadBytes);
        }
    }

    private static byte[] readBoundedBody(HttpExchange exchange, Headers headers, long maxBodyBytes) throws IOException {
        Optional<String> contentLengthHeader = headers.first("Content-Length");
        Optional<String> transferEncodingHeader = headers.first("Transfer-Encoding");
        if (contentLengthHeader.isEmpty() && transferEncodingHeader.isEmpty()) {
            return Request.EMPTY_BYTES;
        }
        int initialCapacity = 256;
        if (contentLengthHeader.isPresent()) {
            try {
                long declaredLength = Long.parseLong(contentLengthHeader.get().trim());
                if (declaredLength == 0) {
                    return Request.EMPTY_BYTES;
                }
                if (declaredLength > maxBodyBytes) {
                    throw new PayloadTooLargeException(maxBodyBytes);
                }
                if (declaredLength > 0 && declaredLength <= READ_BUFFER_SIZE) {
                    initialCapacity = (int) declaredLength;
                }
            } catch (NumberFormatException ignored) {
                // Fall back to bounded stream reading below.
            }
        }

        try (InputStream input = exchange.getRequestBody()) {
            int chunkSize = Math.min(READ_BUFFER_SIZE, Math.max(initialCapacity, 256));
            ByteArrayOutputStream buffer = new ByteArrayOutputStream(initialCapacity);
            byte[] chunk = new byte[chunkSize];
            long totalRead = 0;
            int bytesRead;
            while ((bytesRead = input.read(chunk)) != -1) {
                totalRead += bytesRead;
                if (totalRead > maxBodyBytes) {
                    throw new PayloadTooLargeException(maxBodyBytes);
                }
                buffer.write(chunk, 0, bytesRead);
            }
            return totalRead == 0 ? Request.EMPTY_BYTES : buffer.toByteArray();
        }
    }
}
