# moka-web

`moka-web` is a Java 25 HTTP library built on `jdk.httpserver` and virtual threads. Use the same `HttpApp` for in-memory tests and a running server.

## Try the JSON echo service

With [Moka and JDK 25](https://github.com/xgrimauu/moka#quick-start), clone the release and run the example:

```sh
git clone --branch v0.4.0 --depth 1 https://github.com/xgrimauu/moka-web.git
cd moka-web
moka test examples/echo
moka run examples/echo
```

In another terminal, expect `200 OK` and `{"text":"hello"}`:

```sh
curl -i -H 'Content-Type: application/json' -d '{"text":"hello"}' http://127.0.0.1:8097/echo
```

The example's [moka.toml](examples/echo/moka.toml) points to this checkout. `ServerConfig.defaults()` encodes and decodes JSON with [avaje-jsonb](https://avaje.io/jsonb/). Its annotation processor generates an adapter for every `@Json` record at compile time, so nothing scans the classpath or inspects records at runtime. Use `ServerConfig.defaults(codec)` to plug in another mapper. Compression is off by default: `config.withGzip(1024)` makes the server gzip JSON and text response bodies of at least 1024 bytes when the request's `Accept-Encoding` allows gzip, while `handle` keeps returning the uncompressed record.

Records, enums, `java.time` types, `UUID`, arrays, `List`, `Set` and `Map<String,T>` work out of the box, and `JsonType.of(Object.class)` reads any JSON value into maps, lists and scalars. Unknown fields, `null` for a primitive, malformed JSON and nesting deeper than the thread stack return 400. Missing reference fields arrive as `null`; validate them in the record constructor, where an `IllegalArgumentException` also returns 400. Writing a record without `@Json` fails with 500.

avaje is more lenient than strict JSON in a few places: a repeated key keeps its last value, a missing primitive field reads as `0` or `false`, numbers inside strings such as `"1"` are accepted, and a trailing comma or data after the first JSON value is ignored.

## Make your own

Create a new project and add moka-web. If you're already in an empty project directory, run `moka init` instead of the first two commands.

```sh
moka new echo-api
cd echo-api
moka add github.com/xgrimauu/moka-web@v0.4.0
```

moka-web brings avaje-jsonb with it. Add avaje's annotation processor to your `moka.toml` so your records get adapters:

```toml
[processors]
"io.avaje:avaje-jsonb-generator" = "3.17"
```

Annotate every record that is read from or written as JSON with `@Json`, and keep those records in a named package: avaje cannot generate adapters for the default package.

Delete the generated `src/main/Main.java`, put [Main.java](examples/echo/src/main/echo/Main.java) in `src/main/echo/` and set `main = "echo.Main"` in `moka.toml`. Its POST handler decodes the request into a `Message` record and returns it as JSON:

```java
var echo = Routes.post("/echo", req -> Response.ok(req.body(Message.class)));
```

[EchoTest.java](examples/echo/src/test/echo/EchoTest.java) checks that malformed JSON returns `400`. `handle` runs the same encoding as the server, so its status is the one a client gets, and the response still holds the record to assert on:

```java
var req = Request.post("/echo").withJsonBody("{\"text\":\"hello\"}");
var res = Main.app().handle(req);
assert res.status() == 200;
assert res instanceof Response.Json json && json.body().equals(new Main.Message("hello"));
```

Use Moka 0.4.1 or newer. Moka 0.4.0 can drop avaje's generated adapter registration on an incremental build ([moka#10](https://github.com/xgrimauu/moka/issues/10)).

Applications that plug in their own codec keep working through `ServerConfig.defaults(codec)` or `config.withJsonCodec(codec)`.
