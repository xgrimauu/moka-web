# moka-web

moka-web is an HTTP library for Java 25. It runs on the HTTP server that ships with the JDK, `jdk.httpserver`, and handles each request on its own virtual thread. You use it from projects built with [moka](https://github.com/xgrimauu/moka), a build tool for Java. It is not published to Maven Central. moka fetches it from this Git repository. Its only direct dependency is [avaje-jsonb](https://avaje.io/jsonb/), which reads and writes JSON.

> **Status: alpha.** Not suitable for production use yet. Commands, file formats and APIs can change between releases.

This README describes moka-web 0.4.0, the latest release. The `main` branch has changes that are not in a release yet. [On main, not in a release yet](#on-main-not-in-a-release-yet) lists them.

## What you need

- moka 0.4.1 or newer. [moka's README](https://github.com/xgrimauu/moka#readme) explains how to install it.
- JDK 25. moka's installer sets it up. To use another JDK 25, set `MOKA_JAVA_HOME` to its directory. `moka version` prints the JDK that moka uses.

## Try the example

The repository has a small service in [examples/echo](examples/echo). It answers a POST to `/echo` with the JSON it received. Clone the release and run it:

```sh
git clone --branch v0.4.0 --depth 1 https://github.com/xgrimauu/moka-web.git
cd moka-web
moka test examples/echo
moka run examples/echo
```

In another terminal, send it a message. The service answers `200 OK` with `{"text":"hello"}`:

```sh
curl -i -H 'Content-Type: application/json' -d '{"text":"hello"}' http://127.0.0.1:8097/echo
```

`moka run examples/echo` prints nothing. The service listens on `127.0.0.1:8097` and runs until you press Ctrl-C.

The example's [moka.toml](examples/echo/moka.toml) uses the moka-web code of the checkout around it, not a download.

## Add moka-web to a project

Create a project, add moka-web, and add avaje's annotation processor. An annotation processor is a program the Java compiler runs during the build. avaje's processor writes a JSON adapter for each record marked `@Json`, so nothing inspects your classes at run time.

```sh
moka new tasks
cd tasks
moka add github.com/xgrimauu/moka-web@v0.4.0
moka add --processor io.avaje:avaje-jsonb-generator:3.17
```

`moka add github.com/xgrimauu/moka-web@v0.4.0` also brings in avaje-jsonb. In an existing empty directory, run `moka init` instead of the first two commands.

`moka new` writes `src/main/Main.java`. Delete it and create `src/main/tasks/App.java`:

```java
package tasks;

import io.avaje.jsonb.Json;
import java.io.IOException;
import web.HttpApp;
import web.MokaServer;
import web.Response;
import web.Routes;
import web.ServerConfig;

public class App {
    @Json
    record Task(String title, boolean done) {
        Task {
            if (title == null || title.isBlank()) {
                throw new IllegalArgumentException("title is required");
            }
        }
    }

    static HttpApp app() {
        var config = ServerConfig.defaults().withHost("127.0.0.1").withPort(8080);
        var routes = Routes.of(
                Routes.get("/hello/{name}", req -> Response.text(200, "Hello, " + req.pathParam("name"))),
                Routes.post("/tasks", req -> Response.created(req.body(Task.class))));
        return HttpApp.of(config, routes);
    }

    public static void main(String[] args) throws IOException {
        MokaServer server = MokaServer.start(app());
        System.out.println("Listening on http://127.0.0.1:" + server.port());
    }
}
```

Set `main = "tasks.App"` in `moka.toml`, then start the service with `moka run`. It keeps running until you stop it with Ctrl-C.

```sh
$ curl http://127.0.0.1:8080/hello/Ada
Hello, Ada
$ curl -d '{"title":"Write docs","done":false}' http://127.0.0.1:8080/tasks
{"title":"Write docs","done":false}
$ curl -d '{"title":"","done":false}' http://127.0.0.1:8080/tasks
{"status":400,"title":"Bad Request","detail":"Invalid JSON request body: Invalid value"}
```

Two rules about `@Json` records:

- Mark every record that is read from or written as JSON with `@Json`. Writing a record without it answers 500.
- Keep them in a named package such as `tasks`. avaje cannot generate adapters for classes in the default package, and the build fails.

## What it does

The samples below leave out imports. moka-web's types are in package `web`, `@Json` is `io.avaje.jsonb.Json`, `Task` is the record in `App`, `UTF_8` is `java.nio.charset.StandardCharsets.UTF_8`, and the rest come from the JDK.

Three types carry most of the work:

- A `Handler` is a function from a `Request` to a `Response`. It can throw any exception.
- `Routes` is a list of routes. A route is an HTTP method, a path pattern and a handler.
- An `HttpApp` joins the routes with a `ServerConfig`. You can call it directly in a test, or start a `MokaServer` with it.

### Routes and parameters

`{name}` in a path captures one path segment. `req.query(name)` and `req.header(name)` return a `Param` with methods that parse the value. `config` is a `ServerConfig` like the one in `App`.

```java
var routes = Routes.of(
        Routes.get("/hello/{name}", req -> Response.text(200, "Hello, " + req.pathParam("name"))),
        Routes.get("/sum", req -> {
            int a = req.query("a").requiredInt();
            int b = req.query("b").asInt(0);
            return Response.ok(a + b);
        }));
var app = HttpApp.of(config, routes.prefix("/v1"), Routes.of(Routes.get("/health", req -> Response.ok())));
```

With this app:

- `GET /v1/sum?a=2&b=3` answers `5`, and `GET /v1/sum?a=2` answers `2`.
- `GET /v1/sum` answers 400 with `{"status":400,"title":"Bad Request","detail":"Missing required query parameter: a"}`.
- `GET /v1/sum?a=x` answers 400 with the detail `Invalid query parameter 'a': x`.
- `GET /v1/hello/Ada%20Lovelace` answers `Hello, Ada Lovelace`. Path parameters arrive URL-decoded.
- A trailing slash does not matter: `/v1/sum/` is the same path as `/v1/sum`.
- A path with no route answers 404. A path that has routes, but not for this method, answers 405 with an `Allow` header.
- The server answers `GET`, `POST`, `PUT`, `PATCH`, `DELETE`, `HEAD` and `OPTIONS`. Any other method answers 501.

`prefix` puts a path in front of every route in a group. `HttpApp.of` takes any number of groups. Two routes with the same method and path make `HttpApp.of` throw `IllegalArgumentException`.

Other `Param` methods: `required()`, `notBlank()`, `orNull()`, `orDefault(value)`, `optional()`, `asBoolean(default)`, `requiredEnum(type)`, `asEnum(type)`, `asList()` for comma-separated or repeated values, and `required(parser)` for any type. A missing or unparseable required value answers 400.

`req.pathParam(name)` returns a plain `String`. If you parse it yourself, throw `BadRequestException` for a bad value: `Integer.parseInt(req.pathParam("id"))` on `/tasks/abc` throws `NumberFormatException`, which answers 500.

### JSON bodies

`req.body(Task.class)` in the `App` above turns the request body into a `Task`. `Response.ok(task)` and `Response.created(task)` write it back as JSON, with `Content-Type: application/json; charset=utf-8`. Other ways to read a body:

```java
var routes = Routes.of(
        Routes.post("/tasks/batch", req -> Response.ok(req.bodyList(Task.class).size())),
        Routes.post("/any", req -> Response.ok(req.body(JsonType.of(Object.class)))),
        Routes.post("/notes", req -> Response.text(200, req.bodyText().length() + " characters")));
```

`JsonType.of(Object.class)` reads any JSON value into maps, lists, strings, numbers, booleans and `null`. `JsonType.mapOf(String.class, Object.class)` reads an object whose keys you do not know. moka-web reads the body as JSON whatever the request's `Content-Type` header says. `req.hasContentType("application/json")` checks it if you need to.

Records, enums, `java.time` types such as `LocalDate`, `UUID`, arrays, `List`, `Set` and `Map` with `String` keys work with no extra code.

These requests answer 400:

- malformed JSON, or an empty body;
- a field the record does not have;
- `null` for a primitive field such as `boolean`, or a value of the wrong type;
- nesting deeper than the thread stack allows;
- a record constructor that throws `IllegalArgumentException`.

The `detail` of the answer gives the reason, for example `Invalid JSON request body: Unknown property due`. For a constructor that throws, it is `Invalid JSON request body: Invalid value`, and your message stays on the server.

avaje accepts some input that strict JSON does not:

- a missing field of an object type, such as `String`, arrives as `null`, so check it in the record constructor as `Task` does;
- a missing primitive field reads as `0` or `false`;
- a number inside a string, such as `"1"` for an `int`, is accepted;
- a repeated key keeps its last value;
- a trailing comma, and anything after the first JSON value, are ignored.

### Responses and status codes

A handler returns a `Response`. The static methods on `Response` cover the common cases:

```java
var tasks = Map.of("1", new Task("Write docs", false));
var routes = Routes.of(
        Routes.get("/tasks/{id}", req -> Response.okOrNotFound(Optional.ofNullable(tasks.get(req.pathParam("id"))))),
        Routes.delete("/tasks/{id}", req -> Response.noContent()),
        Routes.get("/tasks.csv", req -> Response.bytes(200, "text/csv", "title,done\nWrite docs,false\n".getBytes(UTF_8))
                .withHeader("Cache-Control", "no-store")));
```

`GET /tasks/1` answers 200 with the task as JSON. `GET /tasks/2` answers 404 with an empty body.

| Method | Status | Body |
| --- | --- | --- |
| `ok(body)`, `created(body)`, `accepted(body)` | 200, 201, 202 | the body as JSON |
| `json(status, body)` | any | the body as JSON |
| `ok()`, `accepted()`, `noContent()`, `notFound()`, `status(code)` | 200, 202, 204, 404, any | empty |
| `okOrNotFound(optional)`, `okOrNoContent(optional)` | 200, or 404 or 204 when empty | the value as JSON |
| `text(status, string)` | any | `text/plain; charset=utf-8` |
| `rawJson(status, string)` | any | a JSON string you already have |
| `bytes(status, contentType, bytes)` | any | bytes with your content type |
| `problem(status, title, detail)` | any | `{"status":…,"title":…,"detail":…}` |

`withHeader(name, value)` sets a header and `addHeader(name, value)` adds one more value. A handler that returns `null` answers 204.

### Errors

An exception thrown by a handler becomes a response through the error policy. The default policy does this:

- `BadRequestException` answers 400, with the exception's message as `detail`.
- `MokaServer.PayloadTooLargeException` answers 413. The server throws it when a body is larger than `maxBodyBytes`.
- Anything else answers 500 with the detail `Internal server error`. The exception's message is not sent to the client.

Error bodies are JSON objects with `status`, `title` and `detail`, sent as `application/json`. An `ErrorPolicy` of your own maps the exceptions you choose and returns `null` for the rest, which then go to the default policy:

```java
ErrorPolicy errors = (req, error) -> switch (error) {
    case NoSuchElementException missing -> Response.problem(404, "Not Found", missing.getMessage());
    default -> null;
};
var config = ServerConfig.defaults().withErrorPolicy(errors);
var routes = Routes.of(
        Routes.get("/owners/{id}", req -> {
            throw new NoSuchElementException("No owner " + req.pathParam("id"));
        }),
        Routes.get("/boom", req -> {
            throw new IllegalStateException("database password is hunter2");
        }));
```

`GET /owners/7` answers 404 with `{"status":404,"title":"Not Found","detail":"No owner 7"}`. `GET /boom` answers 500 with `{"status":500,"title":"Internal Server Error","detail":"Internal server error"}`.

In 0.4.0, moka-web does not log the exception behind a 500. Log it in your error policy if you need it.

### Middleware

Middleware is a function that receives the request and the next handler. It can change the request, answer on its own, or change the response.

```java
var user = Request.AttributeKey.<String>of("user");
Middleware requestId = (req, next) -> next.handle(req).withHeader("X-Request-Id", UUID.randomUUID().toString());
Middleware adminOnly = Middleware.onPrefix("/admin", (req, next) ->
        "secret".equals(req.header("X-Token").orNull())
                ? next.handle(req)
                : Response.problem(401, "Unauthorized", "Missing or wrong X-Token"));
Middleware currentUser = (req, next) -> next.handle(req.withAttribute(user, req.header("X-User").notBlank()));

var config = ServerConfig.defaults().withMiddleware(requestId, adminOnly);
var routes = Routes.of(
        Routes.get("/admin/stats", req -> Response.ok(Map.of("tasks", 1))),
        Routes.get("/me", req -> Response.text(200, req.attribute(user).orElseThrow())).with(currentUser));
```

There are two places to attach middleware:

- `ServerConfig.withMiddleware` runs it for every request, before the router looks for a route. `requestId` adds its header to 404 answers too, and `adminOnly` answers 401 for `/admin/anything` even when no such route exists. The first middleware in the list runs first.
- `with` on a `Route` or on `Routes` runs it only for those routes, after the router has matched one.

A request attribute carries a value from middleware to the handler. `withAttribute` sets it and `attribute` reads it back.

### Configuration

`ServerConfig.defaults()` returns the defaults. Each `with` method returns a new `ServerConfig` with one value changed.

```java
var config = ServerConfig.defaults()
        .withHost("127.0.0.1")
        .withPort(9000)
        .withMaxBodyBytes(1024 * 1024)
        .withShutdownGrace(Duration.ofSeconds(10));
```

| Setting | Default | Method |
| --- | --- | --- |
| Host | `0.0.0.0`, every network interface | `withHost` |
| Port | 8080. Port 0 picks a free port. | `withPort` |
| Connection backlog | 0, the system default | `withBacklog` |
| Largest request body | 10 MiB | `withMaxBodyBytes` |
| Shutdown grace | 5 seconds | `withShutdownGrace` |
| JSON codec | avaje-jsonb | `withJsonCodec`, or `ServerConfig.defaults(codec)` |
| Middleware | none | `withMiddleware` |
| Error policy | the default policy above | `withErrorPolicy` |

moka-web reads no configuration files, profiles or environment variables. Read them yourself and pass the values to these methods. To use another JSON library, implement the two methods of `JsonCodec`, `write` and `read`.

### Testing a handler without a server

`HttpApp.handle` runs a request through the middleware, the router and the error policy in memory. `moka test` runs every `void test*()` method under `src/test` with Java assertions enabled. This test, in `src/test/tasks/AppTest.java`, checks the `App` above:

```java
package tasks;

import web.Request;
import web.Response;

class AppTest {
    void testHello() {
        var res = App.app().handle(Request.get("/hello/Ada"));
        assert res.status() == 200;
        assert res instanceof Response.Text text && text.body().equals("Hello, Ada");
    }

    void testCreateTask() {
        var req = Request.post("/tasks").withJsonBody("{\"title\":\"Write docs\",\"done\":false}");
        var res = App.app().handle(req);
        assert res.status() == 201;
        assert res instanceof Response.Json json && json.body().equals(new App.Task("Write docs", false));
    }

    void testBlankTitleIs400() {
        var req = Request.post("/tasks").withJsonBody("{\"title\":\"\",\"done\":false}");
        assert App.app().handle(req).status() == 400;
    }
}
```

A JSON response still holds the Java object, so a test compares records, not strings. `Request` also has `put(path, object)`, `delete(path)` and `of(method, path)`, and `withHeader`, `withQuery`, `withTextBody` and `withBody(object)`. `Request.post(path, object)` and `Request.put(path, object)` pass an object to the handler without going through JSON.

Put `@Json` records that only your tests use in a different package from your main code. avaje names the class that registers the adapters after the package, for example `tasks.TasksJsonComponent`. Under `moka test`, the copy built from `src/test` hides the one built from `src/main`, and your main records lose their adapters.

In 0.4.0, `handle` returns the response before it is written as JSON. An object that cannot be written, such as a record without `@Json`, passes in `handle` and answers 500 on a real server. The next section shows a test that goes through a real server.

### Starting and stopping the server

`MokaServer.start` binds the port and returns at once. The server runs until `stop()` or `close()` is called, or the process ends. A test can start one on a free port:

```java
void testOverHttp() throws Exception {
    var config = ServerConfig.defaults().withHost("127.0.0.1").withPort(0).withShutdownGrace(Duration.ZERO);
    try (var server = MokaServer.start(config, App.app().router());
         var client = HttpClient.newHttpClient()) {
        var uri = URI.create("http://127.0.0.1:" + server.port() + "/hello/Ada");
        var res = client.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString());
        assert res.statusCode() == 200 && res.body().equals("Hello, Ada");
    }
}
```

`server.port()` returns the port the server got. `Duration` is `java.time.Duration`.

`stop()` waits for requests in flight for up to the shutdown grace. In 0.4.0 it behaves like this:

- The grace counts in whole seconds, so 500 ms becomes 0.
- Once the server has answered a request, `stop()` usually waits the whole grace even when no request is in flight. With the default grace of 5 seconds, 23 of 24 measured calls took 5 seconds and one returned at once.
- After the grace, `stop()` also waits for every handler that is still running to return, with no time limit. With a 1 second grace and a handler that sleeps 6 seconds, it took 6 seconds.

That is why the test above sets the grace to zero.

moka-web adds no shutdown hook. Ctrl-C or `SIGTERM` ends the process without calling `stop()`, and requests in flight are cut off. Call `stop()` from `Runtime.getRuntime().addShutdownHook` if they must finish.

## On main, not in a release yet

These changes are on the `main` branch and will be in the next release. `moka add github.com/xgrimauu/moka-web@v0.4.0` does not include them.

- A `GET` route also answers `HEAD`, with the headers and no body. In 0.4.0, `HEAD` on a `GET` route answers 405.
- `stop()` returns as soon as no request is in flight. After the grace, it interrupts handlers that are still running and returns.
- `HttpApp.handle` writes the JSON the way the server does, so a test sees the same status as a client. A response still holds the Java object.
- A 500 prints the exception's stack trace to standard error.
- `ServerConfig.withGzip(minBytes)` compresses JSON and text bodies of at least `minBytes` bytes when the request's `Accept-Encoding` allows gzip. Compression is off by default. `handle` returns the uncompressed response.

  ```java
  var config = ServerConfig.defaults().withGzip(1024);
  ```

- A server on port 0 and host `0.0.0.0` no longer gets a port that another program holds on `127.0.0.1`.

## What moka-web does not do

If you come from Spring MVC or Javalin, these are missing. Some can be written as middleware or handlers.

- No annotations for routes, no controller scanning and no dependency injection. You build routes and pass objects in plain Java.
- No HTTPS. Put a proxy that terminates TLS in front of it. No HTTP/2.
- No WebSockets, no server-sent events, and no streaming. Request and response bodies are held in memory whole.
- No static files, no HTML templates, no form or multipart parsing, no cookie or session helpers. `bodyText()`, `rawBody()` and headers give you the raw data.
- No built-in CORS, authentication, access log, metrics or OpenAPI generation.
- No validation framework such as Bean Validation. Check values in record constructors or in handlers. `req.body(Task.class, validator)` runs a check after decoding. Throw `BadRequestException` from it to answer 400, because any other exception answers 500.
- Routes match whole path segments only. There are no wildcards, regular expressions or optional segments.
- No automatic `OPTIONS` answer. In 0.4.0, no automatic `HEAD` answer either.
- The default JSON codec refuses fields a record does not name, and there is no option to skip them ([issue 14](https://github.com/xgrimauu/moka-web/issues/14)). Read such input as a `Map` with `JsonType.mapOf(String.class, Object.class)`, or plug in your own `JsonCodec`.
- No response compression in 0.4.0. `withGzip` is on main.
- No request timeouts and no header or connection limits of moka-web's own. `maxBodyBytes` is its only limit. The JDK's HTTP server keeps its own defaults.
- No shutdown hook. See [Starting and stopping the server](#starting-and-stopping-the-server).

## Size and speed

This compares two stacks on one small service. The same JSON service, with the same four tests, was written with moka-web 0.4.0 and with Spring Boot 4.2.1 on Gradle 9.7.1. It was measured on 2 January 2027 on an Apple M4 with JDK 25.0.2, taking the median of 5 rounds on a machine that was not idle.

| | moka-web 0.4.0 | Spring Boot 4.2.1 |
| --- | --- | --- |
| `java -jar` to first HTTP 200 | 98.5 ms | 840 ms |
| Runnable JAR | 0.40 MiB | 19.4 MiB |
| Service memory after 1,201 requests | 82.9 MiB | 198 MiB |
| Median request latency | 0.18 ms | 0.23 ms |

[moka's benchmarks page](https://github.com/xgrimauu/moka/blob/main/docs/benchmarks.md) has the method and the full tables.

## Part of moka

moka-web is one of the libraries around moka:

- [moka](https://github.com/xgrimauu/moka) builds, tests, lints and runs Java projects described by one `moka.toml` file.
- [moka-arch](https://github.com/xgrimauu/moka-arch) checks architecture rules, such as which packages may depend on which, by reading the compiled classes in your tests.

## Licence

[MIT](LICENSE).
