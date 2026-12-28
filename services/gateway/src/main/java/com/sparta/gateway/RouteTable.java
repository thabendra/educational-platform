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

    /**
     * One route. timeoutMs is null for the realtime routes (no timeout); auth is bearer, upload or none;
     * corsCredentials is true only where the browser sends a cookie (stream access, A-35); limits are the request's
     * rate-limit buckets (GW-03), empty when none.
     */
    public record Route(String id, String kind, String path, List<String> methods, String target, Integer timeoutMs,
            String auth, boolean corsCredentials, List<Limit> limits, Pattern pattern) {

        public Route {
            limits = List.copyOf(limits);
        }
    }

    /**
     * One rate-limit bucket of a route (GW-03): bucket user or ip (the general limits) or op (the route's own);
     * subject (op only) is ip, user, user:{param} or {param}; setting names the limit in the settings catalogue,
     * e.g. account.signup.per-ip-per-min (read as sparta.account.signup.per-ip-per-min).
     */
    public record Limit(String bucket, String subject, String setting) {
    }

    /** The CORS rules of common.yaml's x-transport-policy (the allowed origins are a setting, not here). */
    public record Cors(List<String> methods, List<String> allowedHeaders, List<String> exposedHeaders, int maxAgeSec) {

        static final Cors NONE = new Cors(List.of(), List.of(), List.of(), 0);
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
    private final Cors cors;

    RouteTable(List<Route> routes, Cors cors) {
        this.routes = List.copyOf(routes);
        this.cors = cors;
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
        Map<String, Object> file = (Map<String, Object>) yaml;
        List<Route> routes = new ArrayList<>();
        for (Map<String, Object> r : (List<Map<String, Object>>) file.get("routes")) {
            String path = (String) r.get("path");
            List<Limit> limits = new ArrayList<>();
            for (Map<String, Object> l : (List<Map<String, Object>>) r.getOrDefault("limits", List.of())) {
                limits.add(new Limit((String) l.get("bucket"), (String) l.get("subject"), (String) l.get("setting")));
            }
            routes.add(new Route((String) r.get("id"), (String) r.get("kind"), path, (List<String>) r.get("methods"),
                    (String) r.get("target"), (Integer) r.get("timeoutMs"), (String) r.get("auth"),
                    Boolean.TRUE.equals(r.get("corsCredentials")), limits, pattern(path)));
        }
        Map<String, Object> c = (Map<String, Object>) file.get("cors");
        Cors cors = c == null ? Cors.NONE : new Cors(List.copyOf((List<String>) c.get("methods")),
                List.copyOf((List<String>) c.get("allowedHeaders")), List.copyOf((List<String>) c.get("exposedHeaders")),
                (Integer) c.get("maxAgeSec"));
        return new RouteTable(routes, cors);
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

    public Cors cors() {
        return cors;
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
