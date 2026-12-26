package com.sparta.gateway;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import org.springframework.core.io.ClassPathResource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * The routes of deploy/gateway/routes.generated.yaml (GW-01), made from the contracts by gen-gateway-routes.py and
 * packed into the jar. A path or method that is not here never reaches a service: {@link #match} says which route a
 * request takes, or that its path is unknown (404) or its method is not one of the path's (405 with Allow).
 */
public final class RouteTable {

    static final String RESOURCE = "sparta/gateway/routes.generated.yaml";

    /** One route. timeoutMs is null for the realtime routes (no timeout); auth is bearer, upload or none. */
    public record Route(String id, String kind, String path, List<String> methods, String target, Integer timeoutMs,
            String auth, Pattern pattern) {
    }

    /** The outcome of a lookup: the route, or only the methods the path allows (empty: unknown path). */
    public record Match(Route route, Set<String> allowed) {

        public boolean found() {
            return route != null;
        }

        public boolean unknownPath() {
            return route == null && allowed.isEmpty();
        }
    }

    private final List<Route> routes;

    RouteTable(List<Route> routes) {
        this.routes = List.copyOf(routes);
    }

    public static RouteTable load() {
        try (InputStream in = new ClassPathResource(RESOURCE).getInputStream()) {
            return parse(new Yaml(new SafeConstructor(new LoaderOptions())).load(in));
        } catch (IOException e) {
            throw new UncheckedIOException("the route table " + RESOURCE + " is missing from the jar", e);
        }
    }

    @SuppressWarnings("unchecked")
    static RouteTable parse(Object yaml) {
        List<Route> routes = new ArrayList<>();
        for (Map<String, Object> r : (List<Map<String, Object>>) ((Map<String, Object>) yaml).get("routes")) {
            String path = (String) r.get("path");
            routes.add(new Route((String) r.get("id"), (String) r.get("kind"), path, (List<String>) r.get("methods"),
                    (String) r.get("target"), (Integer) r.get("timeoutMs"), (String) r.get("auth"), pattern(path)));
        }
        return new RouteTable(routes);
    }

    /** /v1/uploads/{uploadId}/complete: each {name} is exactly one path segment. */
    static Pattern pattern(String path) {
        StringBuilder regex = new StringBuilder();
        for (String segment : path.substring(1).split("/", -1)) {
            regex.append('/').append(segment.matches("\\{[^/{}]+}") ? "[^/]+" : Pattern.quote(segment));
        }
        return Pattern.compile(regex.toString());
    }

    public List<Route> routes() {
        return routes;
    }

    /** The route for a normalised path and a method. */
    public Match match(String path, String method) {
        Set<String> allowed = new TreeSet<>();
        for (Route route : routes) {
            if (route.pattern().matcher(path).matches()) {
                if (route.methods().contains(method)) {
                    return new Match(route, Set.of());
                }
                allowed.addAll(route.methods());
            }
        }
        return new Match(null, allowed);
    }
}
