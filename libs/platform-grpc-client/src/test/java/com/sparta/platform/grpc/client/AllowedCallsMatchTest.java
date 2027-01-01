package com.sparta.platform.grpc.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * CON-02 AC-8: the call policies and the mesh's allowed calls (PLT-11, deploy/platform/allowed-calls.yaml) agree.
 * A policy without an allowed call is a client the mesh refuses; an allowed gRPC call without a policy is a door
 * nothing uses or limits. GraphQL calls every method with its own limits, so its rows are left out. A method with its
 * own route on a gRPC row (ENG-06: FriendService/AreFriends for chat alone) is allowed only to that route's callers.
 */
class AllowedCallsMatchTest {

    @Test
    void everyPolicyHasAnAllowedCallAndTheOtherWayRound() throws IOException {
        AllowedCalls allowed = AllowedCalls.read();
        List<ClientPolicy> policies = ClientPolicies.load().serviceToService();

        assertThat(policies).isNotEmpty();
        assertThat(mismatches(policies, allowed)).isEmpty();
    }

    @Test
    void everyCallerAndTargetIsAService() throws IOException {
        AllowedCalls allowed = AllowedCalls.read();

        for (ClientPolicy policy : ClientPolicies.load().serviceToService()) {
            assertThat(allowed.services()).as("services of allowed-calls.yaml").contains(policy.caller(),
                    target(policy.method()));
        }
    }

    @Test
    void aPolicyTheMeshWouldRefuseIsFound() throws IOException {
        AllowedCalls allowed = AllowedCalls.read();
        List<ClientPolicy> policies = new ArrayList<>(ClientPolicies.load().serviceToService());
        ClientPolicy channels = ClientPolicies.load().get("video",
                "sparta.engagement.v1.SubscriptionLookupService/GetSubscribedChannels");
        policies.add(new ClientPolicy("worker", channels.method(), channels.limits(), channels.onFailure()));

        assertThat(mismatches(policies, allowed)).containsExactly("worker calls engagement "
                + "(sparta.engagement.v1.SubscriptionLookupService/GetSubscribedChannels) but allowed-calls.yaml has"
                + " no gRPC row for it");
    }

    @Test
    void aCallerOfTheRowButNotOfTheMethodsRouteIsFound() throws IOException {
        AllowedCalls allowed = AllowedCalls.read();
        List<ClientPolicy> policies = new ArrayList<>(ClientPolicies.load().serviceToService());
        ClientPolicy friends = ClientPolicies.load().get("chat", "sparta.engagement.v1.FriendService/AreFriends");
        policies.add(new ClientPolicy("video", friends.method(), friends.limits(), friends.onFailure()));

        assertThat(mismatches(policies, allowed)).containsExactly("video calls engagement "
                + "(sparta.engagement.v1.FriendService/AreFriends) but its route in allowed-calls.yaml lets only [chat]");
    }

    @Test
    void anAllowedCallNoPolicyUsesIsFound() throws IOException {
        AllowedCalls read = AllowedCalls.read();
        Map<String, Set<String>> grpc = new TreeMap<>(read.grpcCallers());
        Set<String> chatCallers = new TreeSet<>(grpc.get("chat"));
        chatCallers.add("video");
        grpc.put("chat", chatCallers);

        assertThat(mismatches(ClientPolicies.load().serviceToService(),
                new AllowedCalls(read.services(), grpc, read.methodCallers())))
                .containsExactly("allowed-calls.yaml lets video call chat over gRPC, but no policy says how");
    }

    /** Both directions; empty when they agree. */
    private static List<String> mismatches(List<ClientPolicy> policies, AllowedCalls allowed) {
        List<String> problems = new ArrayList<>();
        Set<String> used = new TreeSet<>();
        for (ClientPolicy policy : policies) {
            String target = target(policy.method());
            used.add(policy.caller() + " " + target);
            Set<String> routed = allowed.methodCallers().get(policy.method());
            if (routed != null) {
                if (!routed.contains(policy.caller())) {
                    problems.add(policy.caller() + " calls " + target + " (" + policy.method()
                            + ") but its route in allowed-calls.yaml lets only " + routed);
                }
            } else if (!allowed.grpcCallers().getOrDefault(target, Set.of()).contains(policy.caller())) {
                problems.add(policy.caller() + " calls " + target + " (" + policy.method()
                        + ") but allowed-calls.yaml has no gRPC row for it");
            }
        }
        allowed.grpcCallers().forEach((target, callers) -> callers.stream()
                .filter(caller -> !caller.equals("graphql"))
                .filter(caller -> !used.contains(caller + " " + target))
                .forEach(caller -> problems.add("allowed-calls.yaml lets " + caller + " call " + target
                        + " over gRPC, but no policy says how")));
        return problems;
    }

    /** sparta.engagement.v1.FriendService/AreFriends is served by engagement: the proto package names the service. */
    private static String target(String method) {
        return method.split("\\.")[1];
    }

    /**
     * The services; per target service, every caller of its gRPC port (the row's and its routes'); per method with its
     * own route (package.Service/Method), that route's callers.
     */
    private record AllowedCalls(Set<String> services, Map<String, Set<String>> grpcCallers,
            Map<String, Set<String>> methodCallers) {

        static AllowedCalls read() throws IOException {
            Path file = Path.of(System.getProperty("sparta.allowed-calls"));
            Map<?, ?> root = new Yaml(new SafeConstructor(new LoaderOptions()))
                    .load(Files.readString(file, StandardCharsets.UTF_8));
            Set<String> services = new TreeSet<>();
            for (Object service : (List<?>) root.get("services")) {
                services.add(String.valueOf(service));
            }
            Map<String, Set<String>> grpc = new TreeMap<>();
            Map<String, Set<String>> methods = new TreeMap<>();
            for (Object row : (List<?>) root.get("calls")) {
                Map<?, ?> call = (Map<?, ?>) row;
                if ("gRPC".equals(call.get("protocol"))) {
                    Set<String> callers = grpc.computeIfAbsent(String.valueOf(call.get("target")),
                            t -> new TreeSet<>());
                    for (Object caller : (List<?>) call.get("callers")) {
                        callers.add(String.valueOf(caller));
                    }
                    Object routes = call.get("routes");
                    for (Object r : routes == null ? List.of() : (List<?>) routes) {
                        Map<?, ?> route = (Map<?, ?>) r;
                        Set<String> routeCallers = methods.computeIfAbsent(
                                String.valueOf(route.get("path")).substring(1), m -> new TreeSet<>());
                        for (Object caller : (List<?>) route.get("callers")) {
                            routeCallers.add(String.valueOf(caller));
                            callers.add(String.valueOf(caller));
                        }
                    }
                }
            }
            assertThat(grpc).as("gRPC rows in " + file).isNotEmpty();
            return new AllowedCalls(services, grpc, methods);
        }
    }
}
