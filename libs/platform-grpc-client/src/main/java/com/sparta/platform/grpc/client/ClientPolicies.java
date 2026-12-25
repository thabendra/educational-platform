package com.sparta.platform.grpc.client;

import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import com.sparta.platform.grpc.client.CallLimits.Bulkhead;
import com.sparta.platform.grpc.client.CallLimits.CircuitBreaker;
import com.sparta.platform.grpc.client.CallLimits.Retry;
import com.sparta.platform.grpc.client.ClientPolicy.OnFailure;
import io.grpc.Status;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

/**
 * The call policies of contracts/proto/client-policies.yaml (CON-02), read from the contracts jar, checked and with
 * every entry merged with the defaults, field by field ({@code retry: {maxAttempts: 2}} keeps the default
 * {@code onlyFor}, backoff and jitter).
 *
 * <p>The file is checked when it is read, and every problem is reported at once: an unknown key, a method the protos
 * don't have, an unknown {@code onFailure} or status code, a number out of range, a (caller, method) given twice. A
 * service that reads a broken file fails at start-up, never at its first call.
 *
 * <p>The {@code shared.grpc.*} settings (NFR-MA-09) change the defaults only: an entry that sets its own value keeps
 * it, so a tuned default deadline doesn't shorten the 5 s resync calls.
 */
public final class ClientPolicies {

    /** Where the contracts jar carries the file and the protos' descriptor set. */
    static final String POLICIES_RESOURCE = "sparta/contracts/client-policies.yaml";
    static final String DESCRIPTORS_RESOURCE = "sparta/contracts/descriptor_set.desc";

    /** The settings that tune the defaults, and the default each one replaces (section, key). */
    public static final Map<String, List<String>> SETTINGS = settings();

    /** A GraphQL call: GraphQL calls every method, with one set of limits per kind of call. */
    public enum GraphqlCall {
        /** A query field. */
        QUERY("queries"),
        /** A field read from another service than its parent's (WatchVideo.likedByMe): fails open. */
        CROSS_SERVICE_FIELD("crossServiceFields"),
        /** A mutation: never retried by GraphQL (the browser may retry with the same idempotencyKey). */
        MUTATION("mutations");

        private final String key;

        GraphqlCall(String key) {
            this.key = key;
        }
    }

    private static final Set<String> TOP = Set.of("defaults", "service-to-service", "graphql-to-services",
            "errorMapping");
    private static final Set<String> DEFAULTS_KEYS = Set.of("deadlineMs", "retry", "circuitBreaker", "bulkhead",
            "metadata");
    private static final Set<String> ENTRY = Set.of("caller", "method", "deadlineMs", "retry", "circuitBreaker",
            "bulkhead", "onFailure", "use", "why");
    // circuitBreaker and onFailure of a GraphQL kind are notes: the breaker is the target's default, and what a field
    // does on failure is its @timeout in the schema.
    private static final Set<String> GRAPHQL_KEYS = Set.of("deadlineMs", "retry", "circuitBreaker", "onFailure",
            "examples");
    private static final Set<String> RETRY = Set.of("onlyFor", "maxAttempts", "backoffMs", "jitter", "readsOnly");
    private static final Set<String> BREAKER = Set.of("countAs", "openAfterConsecutiveFailures", "openForSec",
            "halfOpenTestCalls");
    private static final Set<String> BULKHEAD = Set.of("maxConcurrentCalls");
    private static final Pattern SERVICE_NAME = Pattern.compile("[a-z][a-z0-9-]*");
    private static final Pattern HEADER = Pattern.compile("[a-z0-9-]+");

    private final CallLimits defaults;
    private final List<String> metadata;
    private final Map<String, ClientPolicy> byCallerAndMethod;
    private final Map<GraphqlCall, CallLimits> graphql;

    private ClientPolicies(CallLimits defaults, List<String> metadata, Map<String, ClientPolicy> byCallerAndMethod,
                           Map<GraphqlCall, CallLimits> graphql) {
        this.defaults = defaults;
        this.metadata = List.copyOf(metadata);
        this.byCallerAndMethod = Map.copyOf(byCallerAndMethod);
        this.graphql = Map.copyOf(graphql);
    }

    /** The policies as the file gives them. */
    public static ClientPolicies load() {
        return load(Map.of());
    }

    /**
     * The policies with the defaults tuned by {@code shared.grpc.*} settings (one of {@link #SETTINGS}, as text).
     *
     * @throws IllegalStateException naming every problem of the file or the settings
     */
    public static ClientPolicies load(Map<String, String> settings) {
        return parse(resource(POLICIES_RESOURCE, "client-policies.yaml"), settings);
    }

    /** The policy for a caller's method. GraphQL uses {@link #graphql(GraphqlCall)}. */
    public ClientPolicy get(String caller, String method) {
        ClientPolicy policy = byCallerAndMethod.get(key(caller, method));
        if (policy == null) {
            throw new IllegalStateException("no policy in client-policies.yaml for caller " + caller + ", method "
                    + method + ": add an entry under service-to-service (CON-02)");
        }
        return policy;
    }

    /** The limits of a GraphQL call of this kind. */
    public CallLimits graphql(GraphqlCall call) {
        return graphql.get(call);
    }

    /** Every service-to-service policy, one per (caller, method). */
    public List<ClientPolicy> serviceToService() {
        return byCallerAndMethod.values().stream()
                .sorted(Comparator.comparing((ClientPolicy p) -> key(p.caller(), p.method())))
                .toList();
    }

    /** The defaults, settings applied. */
    public CallLimits defaults() {
        return defaults;
    }

    /** The headers every call carries (x-user-id, x-user-role, x-request-id). */
    public List<String> metadata() {
        return metadata;
    }

    /** Reads a policies file (the one in the jar, or a test's), checked against the protos of the contracts jar. */
    static ClientPolicies parse(String yaml, Map<String, String> settings) {
        return new Reader(knownMethods()).read(yaml, settings);
    }

    /** sparta.engagement.v1.FriendService/AreFriends for every method of the protos. */
    static Set<String> knownMethods() {
        try (InputStream in = open(DESCRIPTORS_RESOURCE)) {
            Set<String> methods = new TreeSet<>();
            for (FileDescriptorProto file : FileDescriptorSet.parseFrom(in).getFileList()) {
                for (ServiceDescriptorProto service : file.getServiceList()) {
                    for (MethodDescriptorProto method : service.getMethodList()) {
                        methods.add(file.getPackage() + "." + service.getName() + "/" + method.getName());
                    }
                }
            }
            return methods;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read the protos' descriptor set " + DESCRIPTORS_RESOURCE, e);
        }
    }

    private static String key(String caller, String method) {
        return caller + " " + method;
    }

    private static String resource(String name, String what) {
        try (InputStream in = open(name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + what + " from " + name, e);
        }
    }

    private static InputStream open(String name) throws IOException {
        InputStream in = ClientPolicies.class.getClassLoader().getResourceAsStream(name);
        if (in == null) {
            throw new IOException(name + " is not on the classpath: is libs/contracts-grpc a dependency?");
        }
        return in;
    }

    private static Map<String, List<String>> settings() {
        Map<String, List<String>> settings = new LinkedHashMap<>();
        settings.put("shared.grpc.default-deadline-ms", List.of("", "deadlineMs"));
        settings.put("shared.grpc.retry.max-attempts", List.of("retry", "maxAttempts"));
        settings.put("shared.grpc.retry.backoff-ms", List.of("retry", "backoffMs"));
        settings.put("shared.grpc.breaker.consecutive-failures",
                List.of("circuitBreaker", "openAfterConsecutiveFailures"));
        settings.put("shared.grpc.breaker.open-sec", List.of("circuitBreaker", "openForSec"));
        settings.put("shared.grpc.bulkhead.max-concurrent", List.of("bulkhead", "maxConcurrentCalls"));
        return Collections.unmodifiableMap(settings);
    }

    /** One reading of the file: collects every problem, then fails once with all of them. */
    private static final class Reader {

        private final Set<String> methods;
        private final List<String> problems = new ArrayList<>();

        Reader(Set<String> methods) {
            this.methods = methods;
        }

        ClientPolicies read(String yaml, Map<String, String> settings) {
            Map<?, ?> root = yamlMap(yaml);
            keys("client-policies.yaml", root, TOP);

            Map<String, Object> rawDefaults = copy(map("defaults", root.get("defaults")));
            keys("defaults", rawDefaults, DEFAULTS_KEYS);
            applySettings(rawDefaults, settings);
            CallLimits defaults = limits("defaults", Map.of(), rawDefaults);
            List<String> metadata = metadata(rawDefaults.get("metadata"));
            if (!problems.isEmpty()) {
                return fail();   // every entry builds on the defaults: one mistake there, reported once
            }

            Map<String, ClientPolicy> policies = new LinkedHashMap<>();
            List<?> entries = list("service-to-service", root.get("service-to-service"));
            for (int i = 0; i < entries.size(); i++) {
                entry("service-to-service[" + i + "]", entries.get(i), rawDefaults, policies);
            }

            Map<GraphqlCall, CallLimits> graphql = new LinkedHashMap<>();
            Map<?, ?> rawGraphql = map("graphql-to-services", root.get("graphql-to-services"));
            keys("graphql-to-services", rawGraphql,
                    Set.of(GraphqlCall.QUERY.key, GraphqlCall.CROSS_SERVICE_FIELD.key, GraphqlCall.MUTATION.key));
            for (GraphqlCall call : GraphqlCall.values()) {
                String where = "graphql-to-services." + call.key;
                Map<?, ?> raw = map(where, rawGraphql.get(call.key));
                keys(where, raw, GRAPHQL_KEYS);
                Map<String, Object> limits = copy(raw);
                if (!(limits.get("circuitBreaker") instanceof Map<?, ?>)) {
                    limits.remove("circuitBreaker");            // a note: the target's default breaker
                }
                graphql.put(call, limits(where, rawDefaults, limits));
            }

            if (!problems.isEmpty()) {
                return fail();
            }
            return new ClientPolicies(defaults, metadata, policies, graphql);
        }

        private ClientPolicies fail() {
            throw new IllegalStateException("client-policies.yaml has " + problems.size() + " problem(s):\n  - "
                    + String.join("\n  - ", problems));
        }

        private void entry(String where, Object rawEntry, Map<String, Object> rawDefaults,
                           Map<String, ClientPolicy> policies) {
            Map<?, ?> entry = map(where, rawEntry);
            keys(where, entry, ENTRY);
            String method = text(where, entry, "method");
            if (method != null && !methods.contains(method)) {
                problems.add(where + ": method " + method + " is not in the protos (package.Service/Method)");
            }
            where = where + " (" + method + ")";
            OnFailure onFailure = onFailure(where, entry.get("onFailure"));
            CallLimits limits = limits(where, rawDefaults, entry);
            for (String caller : callers(where, entry.get("caller"))) {
                if (method == null || onFailure == null || limits == null) {
                    continue;
                }
                ClientPolicy policy = new ClientPolicy(caller, method, limits, onFailure);
                if (policies.putIfAbsent(key(caller, method), policy) != null) {
                    problems.add(where + ": caller " + caller + " has a policy for this method already");
                }
            }
        }

        /** The limits of an entry over a base (the defaults): each section merged key by key. */
        private CallLimits limits(String where, Map<?, ?> base, Map<?, ?> entry) {
            Map<String, Object> retry = section(where, "retry", base, entry, RETRY);
            Map<String, Object> breaker = section(where, "circuitBreaker", base, entry, BREAKER);
            Map<String, Object> bulkhead = section(where, "bulkhead", base, entry, BULKHEAD);
            Object deadline = entry.containsKey("deadlineMs") ? entry.get("deadlineMs") : base.get("deadlineMs");
            int before = problems.size();
            CallLimits limits = new CallLimits(
                    Duration.ofMillis(number(where, "deadlineMs", deadline, 1)),
                    new Retry(codes(where + ".retry", retry, "onlyFor"),
                            number(where + ".retry", "maxAttempts", retry.get("maxAttempts"), 1),
                            Duration.ofMillis(number(where + ".retry", "backoffMs", retry.get("backoffMs"), 0)),
                            flag(where + ".retry", retry, "jitter"),
                            flag(where + ".retry", retry, "readsOnly")),
                    new CircuitBreaker(codes(where + ".circuitBreaker", breaker, "countAs"),
                            number(where + ".circuitBreaker", "openAfterConsecutiveFailures",
                                    breaker.get("openAfterConsecutiveFailures"), 1),
                            Duration.ofSeconds(number(where + ".circuitBreaker", "openForSec",
                                    breaker.get("openForSec"), 1)),
                            number(where + ".circuitBreaker", "halfOpenTestCalls",
                                    breaker.get("halfOpenTestCalls"), 1)),
                    new Bulkhead(number(where + ".bulkhead", "maxConcurrentCalls",
                            bulkhead.get("maxConcurrentCalls"), 1)));
            return problems.size() == before ? limits : null;
        }

        private Map<String, Object> section(String where, String name, Map<?, ?> base, Map<?, ?> entry,
                                            Set<String> allowed) {
            Map<String, Object> merged = copy(base.get(name) instanceof Map<?, ?> m ? m : Map.of());
            if (entry.containsKey(name)) {
                Map<?, ?> own = map(where + "." + name, entry.get(name));
                keys(where + "." + name, own, allowed);
                own.forEach((k, v) -> merged.put(String.valueOf(k), v));
            }
            return merged;
        }

        private void applySettings(Map<String, Object> rawDefaults, Map<String, String> settings) {
            settings.forEach((name, value) -> {
                List<String> target = SETTINGS.get(name);
                if (target == null) {
                    problems.add("setting " + name + " is not one of " + SETTINGS.keySet());
                    return;
                }
                Integer number;
                try {
                    number = Integer.valueOf(value.trim());
                } catch (NumberFormatException e) {
                    problems.add("setting " + name + " must be a whole number, not '" + value + "'");
                    return;
                }
                if (target.get(0).isEmpty()) {
                    rawDefaults.put(target.get(1), number);
                } else {
                    Map<String, Object> section = copy(rawDefaults.get(target.get(0)) instanceof Map<?, ?> m
                            ? m : Map.of());
                    section.put(target.get(1), number);
                    rawDefaults.put(target.get(0), section);
                }
            });
        }

        private List<String> callers(String where, Object raw) {
            List<?> names = raw instanceof List<?> l ? l : raw == null ? List.of() : List.of(raw);
            if (names.isEmpty()) {
                problems.add(where + ": caller is missing");
            }
            List<String> callers = new ArrayList<>();
            for (Object name : names) {
                if (!(name instanceof String caller) || !SERVICE_NAME.matcher(caller).matches()) {
                    problems.add(where + ": caller " + name + " is not a service name");
                } else if (caller.equals("graphql")) {
                    problems.add(where + ": graphql's limits are under graphql-to-services, not per method");
                } else {
                    callers.add(caller);
                }
            }
            return callers;
        }

        private OnFailure onFailure(String where, Object raw) {
            for (OnFailure value : OnFailure.values()) {
                if (value.name().equals(raw)) {
                    return value;
                }
            }
            problems.add(where + ": onFailure " + (raw == null ? "is missing" : raw + " is not one of "
                    + List.of(OnFailure.values())));
            return null;
        }

        private List<String> metadata(Object raw) {
            List<String> headers = new ArrayList<>();
            for (Object header : list("defaults.metadata", raw)) {
                if (header instanceof String h && HEADER.matcher(h).matches()) {
                    headers.add(h);
                } else {
                    problems.add("defaults.metadata: " + header + " is not a lower-case header name");
                }
            }
            return headers;
        }

        private Set<Status.Code> codes(String where, Map<?, ?> section, String key) {
            Set<Status.Code> codes = EnumSet.noneOf(Status.Code.class);
            for (Object raw : list(where + "." + key, section.get(key))) {
                Status.Code code = null;
                for (Status.Code candidate : Status.Code.values()) {
                    if (candidate.name().equals(raw) && candidate != Status.Code.OK) {
                        code = candidate;
                    }
                }
                if (code == null) {
                    problems.add(where + "." + key + ": " + raw + " is not a gRPC error status");
                } else {
                    codes.add(code);
                }
            }
            return codes;
        }

        private int number(String where, String key, Object raw, int min) {
            if (raw instanceof Integer n && n >= min) {
                return n;
            }
            problems.add(where + "." + key + (raw == null ? " is missing" : " must be a whole number >= " + min
                    + ", not " + raw));
            return min;
        }

        private boolean flag(String where, Map<?, ?> section, String key) {
            if (section.get(key) instanceof Boolean b) {
                return b;
            }
            problems.add(where + "." + key + (section.get(key) == null ? " is missing" : " must be true or false"));
            return false;
        }

        private String text(String where, Map<?, ?> map, String key) {
            if (map.get(key) instanceof String s && !s.isBlank()) {
                return s;
            }
            problems.add(where + ": " + key + " is missing");
            return null;
        }

        private void keys(String where, Map<?, ?> map, Set<String> allowed) {
            for (Object key : map.keySet()) {
                if (!allowed.contains(String.valueOf(key))) {
                    problems.add(where + ": unknown key " + key + " (known: " + new TreeSet<>(allowed) + ")");
                }
            }
        }

        private Map<?, ?> map(String where, Object raw) {
            if (raw instanceof Map<?, ?> m) {
                return m;
            }
            problems.add(where + (raw == null ? " is missing" : " must be a map"));
            return Map.of();
        }

        private List<?> list(String where, Object raw) {
            if (raw instanceof List<?> l) {
                return l;
            }
            problems.add(where + (raw == null ? " is missing" : " must be a list"));
            return List.of();
        }

        private static Map<String, Object> copy(Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((k, v) -> copy.put(String.valueOf(k), v));
            return copy;
        }

        private static Map<?, ?> yamlMap(String yaml) {
            LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            try {
                Object root = new Yaml(new SafeConstructor(options)).load(yaml);
                if (root instanceof Map<?, ?> m) {
                    return m;
                }
                throw new IllegalStateException("client-policies.yaml must be a map at the top");
            } catch (YAMLException e) {
                throw new IllegalStateException("client-policies.yaml is not valid YAML: " + e.getMessage(), e);
            }
        }
    }
}
