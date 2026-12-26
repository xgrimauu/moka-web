package web;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

public final class HttpApp {

    record Encoded(Response response, byte[] jsonBytes) {
    }

    private final ServerConfig config;
    private final Router router;
    private final Map<Route, Handler> compiledRouteHandlers;
    private final Handler pipeline;

    private HttpApp(ServerConfig config, Router router) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.router = Objects.requireNonNull(router, "router must not be null");
        Map<Route, Handler> compiled = new IdentityHashMap<>();
        for (Route route : router.routes()) {
            if (!route.middleware().isEmpty()) {
                compiled.put(route, applyMiddleware(route.handler(), route.middleware()));
            }
        }
        this.compiledRouteHandlers = compiled.isEmpty() ? Map.of() : compiled;
        Handler errorGuardedDispatch = request -> {
            try {
                return dispatch(request);
            } catch (Throwable error) {
                return mapError(request, error);
            }
        };
        this.pipeline = applyMiddleware(errorGuardedDispatch, config.middleware());
    }

    public static HttpApp of(ServerConfig config, Router router) {
        return new HttpApp(config, router);
    }

    public static HttpApp of(ServerConfig config, Routes... groups) {
        return new HttpApp(config, Router.of(groups));
    }

    public ServerConfig config() {
        return config;
    }

    public Router router() {
        return router;
    }

    public Response handle(Request request) {
        return respond(request).response();
    }

    Encoded respond(Request request) {
        Objects.requireNonNull(request, "request must not be null");
        Request prepared = request.withCodec(config.jsonCodec());
        Response response;
        try {
            response = pipeline.handle(prepared);
        } catch (Throwable error) {
            response = mapError(prepared, error);
        }
        try {
            return encode(response != null ? response : Response.noContent());
        } catch (Throwable encodeFailure) {
            return respondToError(prepared, encodeFailure);
        }
    }

    Encoded respondToError(Request request, Throwable error) {
        try {
            return encode(mapError(request, error));
        } catch (Throwable encodeFailure) {
            encodeFailure.printStackTrace();
            return encode(Response.problem(500, "Internal Server Error", "Failed to serialize response"));
        }
    }

    private Response mapError(Request request, Throwable error) {
        Response mapped;
        try {
            Response custom = config.errorPolicy().map(request, error);
            mapped = custom != null ? custom : ErrorPolicy.defaults().map(request, error);
        } catch (Throwable policyFailure) {
            error.addSuppressed(policyFailure);
            mapped = Response.problem(500, "Internal Server Error", "Internal server error");
        }
        if (mapped.status() >= 500) {
            error.printStackTrace();
        }
        return mapped;
    }

    private Encoded encode(Response response) {
        if (!(response instanceof Response.Json json)) {
            return new Encoded(response, null);
        }
        if (json.body() instanceof Response.ErrorBody errorBody) {
            return new Encoded(response, errorBody.toJsonBytes());
        }
        JsonCodec codec = config.jsonCodec();
        if (codec == null) {
            throw new IllegalStateException("ServerConfig has no JsonCodec configured");
        }
        return new Encoded(response, codec.write(json.body()));
    }

    private Response dispatch(Request request) throws Exception {
        Router.Match match = router.matchNormalized(request.method(), request.path());
        return switch (match) {
            case Router.Match.NotFound() ->
                    Response.problem(404, "Not Found", "No route for " + request.method() + " " + request.path());
            case Router.Match.MethodNotAllowed(Set<HttpMethod> allowedMethods) -> {
                String allowHeader = allowedMethods.stream()
                        .map(Enum::name)
                        .collect(Collectors.joining(", "));
                yield Response.problem(
                        405,
                        "Method Not Allowed",
                        "Method " + request.method() + " not allowed on " + request.path())
                        .withHeader("Allow", allowHeader);
            }
            case Router.Match.Matched(Route route, String routePattern, Map<String, String> pathParams) -> {
                Request matchedRequest = request.withRouteMatch(routePattern, pathParams);
                Handler routeChain = compiledRouteHandlers.getOrDefault(route, route.handler());
                Response response = routeChain.handle(matchedRequest);
                yield response != null ? response : Response.noContent();
            }
        };
    }

    private static Handler applyMiddleware(Handler target, List<Middleware> middlewareList) {
        Handler chain = target;
        for (int index = middlewareList.size() - 1; index >= 0; index--) {
            Middleware current = middlewareList.get(index);
            Handler next = chain;
            chain = request -> current.handle(request, next);
        }
        return chain;
    }
}
