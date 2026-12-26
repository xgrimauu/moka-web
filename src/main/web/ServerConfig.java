package web;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;

public record ServerConfig(
        String host,
        int port,
        int backlog,
        long maxBodyBytes,
        Duration shutdownGrace,
        JsonCodec jsonCodec,
        List<Middleware> middleware,
        ErrorPolicy errorPolicy,
        OptionalInt gzipMinBytes) {

    public static final String DEFAULT_HOST = "0.0.0.0";
    public static final int DEFAULT_PORT = 8080;
    public static final long DEFAULT_MAX_BODY_BYTES = 10L * 1024 * 1024;
    public static final Duration DEFAULT_SHUTDOWN_GRACE = Duration.ofSeconds(5);

    public ServerConfig {
        host = (host == null || host.isBlank()) ? DEFAULT_HOST : host.trim();
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port must be between 0 and 65535, got: " + port);
        }
        if (backlog < 0) {
            throw new IllegalArgumentException("backlog must not be negative, got: " + backlog);
        }
        if (maxBodyBytes < 0) {
            throw new IllegalArgumentException("maxBodyBytes must not be negative, got: " + maxBodyBytes);
        }
        shutdownGrace = shutdownGrace != null ? shutdownGrace : DEFAULT_SHUTDOWN_GRACE;
        if (shutdownGrace.isNegative()) {
            throw new IllegalArgumentException("shutdownGrace must not be negative");
        }
        middleware = middleware == null ? List.of() : List.copyOf(middleware);
        errorPolicy = errorPolicy != null ? errorPolicy : ErrorPolicy.defaults();
        gzipMinBytes = gzipMinBytes != null ? gzipMinBytes : OptionalInt.empty();
        if (gzipMinBytes.isPresent() && gzipMinBytes.getAsInt() < 1) {
            throw new IllegalArgumentException("gzipMinBytes must be at least 1, got: " + gzipMinBytes.getAsInt());
        }
    }

    public static ServerConfig defaults() {
        return defaults(AvajeJsonCodec.INSTANCE);
    }

    public static ServerConfig defaults(JsonCodec jsonCodec) {
        return new ServerConfig(
                DEFAULT_HOST,
                DEFAULT_PORT,
                0,
                DEFAULT_MAX_BODY_BYTES,
                DEFAULT_SHUTDOWN_GRACE,
                Objects.requireNonNull(jsonCodec, "jsonCodec must not be null"),
                List.of(),
                ErrorPolicy.defaults(),
                OptionalInt.empty());
    }

    public ServerConfig withHost(String newHost) {
        return new ServerConfig(
                newHost, port, backlog, maxBodyBytes, shutdownGrace, jsonCodec, middleware, errorPolicy, gzipMinBytes);
    }

    public ServerConfig withPort(int newPort) {
        return new ServerConfig(
                host, newPort, backlog, maxBodyBytes, shutdownGrace, jsonCodec, middleware, errorPolicy, gzipMinBytes);
    }

    public ServerConfig withBacklog(int newBacklog) {
        return new ServerConfig(
                host, port, newBacklog, maxBodyBytes, shutdownGrace, jsonCodec, middleware, errorPolicy, gzipMinBytes);
    }

    public ServerConfig withMaxBodyBytes(long newMaxBodyBytes) {
        return new ServerConfig(
                host, port, backlog, newMaxBodyBytes, shutdownGrace, jsonCodec, middleware, errorPolicy, gzipMinBytes);
    }

    public ServerConfig withShutdownGrace(Duration newShutdownGrace) {
        return new ServerConfig(
                host, port, backlog, maxBodyBytes, newShutdownGrace, jsonCodec, middleware, errorPolicy, gzipMinBytes);
    }

    public ServerConfig withJsonCodec(JsonCodec newJsonCodec) {
        return new ServerConfig(
                host, port, backlog, maxBodyBytes, shutdownGrace, newJsonCodec, middleware, errorPolicy, gzipMinBytes);
    }

    public ServerConfig withMiddleware(Middleware... globalMiddleware) {
        Objects.requireNonNull(globalMiddleware, "middleware must not be null");
        return withMiddleware(List.of(globalMiddleware));
    }

    public ServerConfig withMiddleware(List<Middleware> globalMiddleware) {
        Objects.requireNonNull(globalMiddleware, "middleware must not be null");
        return new ServerConfig(
                host, port, backlog, maxBodyBytes, shutdownGrace, jsonCodec, List.copyOf(globalMiddleware), errorPolicy,
                gzipMinBytes);
    }

    public ServerConfig withGzip(int minBytes) {
        return new ServerConfig(
                host, port, backlog, maxBodyBytes, shutdownGrace, jsonCodec, middleware, errorPolicy,
                OptionalInt.of(minBytes));
    }

    public ServerConfig withErrorPolicy(ErrorPolicy newErrorPolicy) {
        Objects.requireNonNull(newErrorPolicy, "errorPolicy must not be null");
        return new ServerConfig(
                host, port, backlog, maxBodyBytes, shutdownGrace, jsonCodec, middleware, newErrorPolicy, gzipMinBytes);
    }
}
