package web;

import io.avaje.json.JsonException;
import io.avaje.jsonb.Jsonb;
import io.avaje.jsonb.Types;
import java.lang.reflect.Type;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** The default codec: avaje-jsonb adapters, generated at compile time for {@code @Json} records. */
final class AvajeJsonCodec implements JsonCodec {
    static final JsonCodec INSTANCE = new AvajeJsonCodec();

    private static final JsonType<String> STRING = JsonType.of(String.class);
    // avaje messages end with " at position: N, following: `<input excerpt>`"; the excerpt can echo other fields.
    private static final Pattern LOCATION = Pattern.compile("(\\s+at)+ position:.*", Pattern.DOTALL);

    private final Jsonb jsonb = Jsonb.builder()
            .failOnUnknown(true)
            .failOnNullPrimitives(true)
            .serializeNulls(true)
            .serializeEmpty(true)
            .build();
    private final Map<JsonType<?>, io.avaje.jsonb.JsonType<?>> types = new ConcurrentHashMap<>();

    private AvajeJsonCodec() {
    }

    @Override
    public byte[] write(Object value) {
        try {
            return jsonb.toJsonBytes(value);
        } catch (JsonException e) {
            throw new CodecException("Cannot encode value", e);
        } catch (StackOverflowError e) {
            throw new CodecException("JSON nesting too deep", e);
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T read(byte[] body, JsonType<T> type) {
        // Outside the try: a type without a generated adapter (missing @Json) is a server bug, not bad input.
        var adapter = (io.avaje.jsonb.JsonType<T>) types.computeIfAbsent(type, t -> jsonb.type(avajeType(t)));
        try {
            return adapter.fromJson(body);
        } catch (JsonException e) {
            throw new CodecException(describe(e), e);
        } catch (IllegalArgumentException e) {
            // A record constructor or a value adapter (enum, UUID) rejected a value; its message may expose internals.
            throw new CodecException("Invalid value", e);
        } catch (StackOverflowError e) {
            throw new CodecException("JSON nesting too deep", e);
        } catch (RuntimeException e) {
            // avaje reports unknown fields as IllegalStateException and malformed UTF-8 can surface as an index
            // error; both are bad input. The same exception thrown by a record's own code is a server bug.
            if (!raisedByAvaje(e)) throw e;
            throw new CodecException(describe(e), e);
        }
    }

    private static Type avajeType(JsonType<?> type) {
        return switch (type) {
            case JsonType.OfClass<?> c -> c.type();
            case JsonType.OfList<?> l -> Types.listOf(avajeType(l.elementType()));
            case JsonType.OfMap<?, ?> m -> {
                if (!m.keyType().equals(STRING)) throw new IllegalArgumentException("JSON object keys must be String");
                yield Types.mapOf(avajeType(m.valueType()));
            }
        };
    }

    private static boolean raisedByAvaje(Throwable error) {
        for (StackTraceElement frame : error.getStackTrace()) {
            String owner = frame.getClassName();
            if (!owner.startsWith("java.") && !owner.startsWith("jdk.") && !owner.startsWith("sun.")) {
                return owner.startsWith("io.avaje.");
            }
        }
        return false;
    }

    private static String describe(RuntimeException error) {
        String message = error.getMessage();
        return message == null ? "Malformed JSON" : LOCATION.matcher(message).replaceFirst("");
    }
}
