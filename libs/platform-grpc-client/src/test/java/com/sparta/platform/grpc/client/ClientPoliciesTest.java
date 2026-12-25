package com.sparta.platform.grpc.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sparta.platform.grpc.client.ClientPolicies.GraphqlCall;
import com.sparta.platform.grpc.client.ClientPolicy.OnFailure;
import io.grpc.Status;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The policy loader (CON-02): the real file from the contracts jar, merging, settings and every kind of mistake. */
class ClientPoliciesTest {

    private static final String ARE_FRIENDS = "sparta.engagement.v1.FriendService/AreFriends";
    private static final String LIST_SUBSCRIBERS = "sparta.engagement.v1.SubscriptionLookupService/ListSubscribers";
    private static final String LIST_ACCOUNTS = "sparta.account.v1.AccountSyncService/ListAccountsForSync";

    @Test
    void anEntryKeepsItsOwnValuesAndTakesTheRestFromTheDefaults() {
        ClientPolicy friends = ClientPolicies.load().get("chat", ARE_FRIENDS);

        assertThat(friends.onFailure()).isEqualTo(OnFailure.FAIL_CLOSED);
        CallLimits limits = friends.limits();
        assertThat(limits.deadline()).isEqualTo(Duration.ofMillis(1000));
        assertThat(limits.retry().maxAttempts()).isEqualTo(2);                       // its own
        assertThat(limits.retry().onlyFor()).containsExactly(Status.Code.UNAVAILABLE); // the defaults'
        assertThat(limits.retry().backoff()).isEqualTo(Duration.ofMillis(100));
        assertThat(limits.retry().jitter()).isTrue();
        assertThat(limits.retry().readsOnly()).isTrue();
        assertThat(limits.circuitBreaker().countAs()).containsExactlyInAnyOrder(Status.Code.UNAVAILABLE,
                Status.Code.DEADLINE_EXCEEDED, Status.Code.INTERNAL);
        assertThat(limits.circuitBreaker().openAfterConsecutiveFailures()).isEqualTo(5);
        assertThat(limits.circuitBreaker().openFor()).isEqualTo(Duration.ofSeconds(30));
        assertThat(limits.circuitBreaker().halfOpenTestCalls()).isEqualTo(1);
        assertThat(limits.bulkhead().maxConcurrentCalls()).isEqualTo(50);

        CallLimits subscribers = ClientPolicies.load().get("notification", LIST_SUBSCRIBERS).limits();
        assertThat(subscribers.deadline()).isEqualTo(Duration.ofMillis(2000));
        assertThat(subscribers.retry().maxAttempts()).isEqualTo(3);
        assertThat(subscribers.retry().backoff()).isEqualTo(Duration.ofMillis(500));
        assertThat(ClientPolicies.load().get("notification", LIST_SUBSCRIBERS).onFailure())
                .isEqualTo(OnFailure.RETRY_LATER);
    }

    @Test
    void anEntryWithSeveralCallersGivesEachItsPolicy() {
        ClientPolicies policies = ClientPolicies.load();

        for (String caller : new String[] {"video", "engagement", "chat"}) {
            assertThat(policies.get(caller, LIST_ACCOUNTS).caller()).isEqualTo(caller);
            assertThat(policies.get(caller, LIST_ACCOUNTS).limits().deadline()).isEqualTo(Duration.ofSeconds(5));
        }
        assertThat(policies.serviceToService()).filteredOn(p -> p.method().equals(LIST_ACCOUNTS)).hasSize(3);
    }

    @Test
    void aCallWithoutAPolicyFailsNamingTheMethod() {   // the basis of AC-3
        ClientPolicies policies = ClientPolicies.load();

        assertThatThrownBy(() -> policies.get("chat", "sparta.video.v1.VideoService/DeleteVideo"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("caller chat")
                .hasMessageContaining("sparta.video.v1.VideoService/DeleteVideo");
        assertThatThrownBy(() -> policies.get("video", ARE_FRIENDS))   // the method has a policy, not for video
                .hasMessageContaining(ARE_FRIENDS);
    }

    @Test
    void graphqlHasOneSetOfLimitsPerKindOfCall() {
        ClientPolicies policies = ClientPolicies.load();

        CallLimits query = policies.graphql(GraphqlCall.QUERY);
        assertThat(query.deadline()).isEqualTo(Duration.ofSeconds(2));
        assertThat(query.retry().maxAttempts()).isEqualTo(2);
        assertThat(query.circuitBreaker()).isEqualTo(policies.defaults().circuitBreaker());

        assertThat(policies.graphql(GraphqlCall.CROSS_SERVICE_FIELD).deadline()).isEqualTo(Duration.ofSeconds(1));

        CallLimits mutation = policies.graphql(GraphqlCall.MUTATION);
        assertThat(mutation.deadline()).isEqualTo(Duration.ofSeconds(3));
        assertThat(mutation.retry().maxAttempts()).isEqualTo(1);   // never retried by GraphQL
        assertThat(mutation.bulkhead()).isEqualTo(policies.defaults().bulkhead());
    }

    @Test
    void everyCallCarriesTheUserAndRequestHeaders() {
        assertThat(ClientPolicies.load().metadata()).containsExactly("x-user-id", "x-user-role", "x-request-id");
    }

    @Test
    void theSettingsChangeTheDefaultsButNotWhatAnEntrySetsItself() {
        ClientPolicies tuned = ClientPolicies.load(Map.of(
                "shared.grpc.default-deadline-ms", "1500",
                "shared.grpc.retry.backoff-ms", "250",
                "shared.grpc.breaker.consecutive-failures", "8",
                "shared.grpc.breaker.open-sec", "60",
                "shared.grpc.bulkhead.max-concurrent", "20",
                "shared.grpc.retry.max-attempts", "4"));

        assertThat(tuned.defaults().deadline()).isEqualTo(Duration.ofMillis(1500));
        assertThat(tuned.defaults().retry().maxAttempts()).isEqualTo(4);

        CallLimits friends = tuned.get("chat", ARE_FRIENDS).limits();
        assertThat(friends.deadline()).isEqualTo(Duration.ofMillis(1000));         // its own
        assertThat(friends.retry().maxAttempts()).isEqualTo(2);                     // its own
        assertThat(friends.retry().backoff()).isEqualTo(Duration.ofMillis(250));   // the tuned default
        assertThat(friends.circuitBreaker().openAfterConsecutiveFailures()).isEqualTo(8);
        assertThat(friends.circuitBreaker().openFor()).isEqualTo(Duration.ofSeconds(60));
        assertThat(friends.bulkhead().maxConcurrentCalls()).isEqualTo(20);

        assertThat(tuned.get("notification", LIST_SUBSCRIBERS).limits().retry().backoff())
                .isEqualTo(Duration.ofMillis(500));                                 // its own
        assertThat(tuned.graphql(GraphqlCall.MUTATION).retry().maxAttempts()).isEqualTo(1);
    }

    @Test
    void anEntryWithoutADeadlineTakesTheTunedDefault() {
        String file = realFile().replace("""
                    method: sparta.engagement.v1.FriendService/AreFriends
                    use: invite and accept (§5.9)
                    deadlineMs: 1000
                """, """
                    method: sparta.engagement.v1.FriendService/AreFriends
                    use: invite and accept (§5.9)
                """);
        assertThat(file).isNotEqualTo(realFile());

        assertThat(ClientPolicies.parse(file, Map.of("shared.grpc.default-deadline-ms", "1500"))
                .get("chat", ARE_FRIENDS).limits().deadline()).isEqualTo(Duration.ofMillis(1500));
    }

    @Test
    void anUnknownOrBadSettingFails() {
        assertThatThrownBy(() -> ClientPolicies.load(Map.of("shared.grpc.deadline", "1500")))
                .hasMessageContaining("setting shared.grpc.deadline is not one of");
        assertThatThrownBy(() -> ClientPolicies.load(Map.of("shared.grpc.default-deadline-ms", "1.5s")))
                .hasMessageContaining("must be a whole number, not '1.5s'");
        assertThatThrownBy(() -> ClientPolicies.load(Map.of("shared.grpc.default-deadline-ms", "0")))
                .hasMessageContaining("defaults.deadlineMs must be a whole number >= 1, not 0");
    }

    @Test
    void aMethodTheProtosDontHaveFails() {
        assertProblem(change("method: " + ARE_FRIENDS, "method: sparta.engagement.v1.FriendService/AreFriend"),
                "method sparta.engagement.v1.FriendService/AreFriend is not in the protos");
    }

    @Test
    void anUnknownOnFailureFails() {
        assertProblem(change("onFailure: FAIL_CLOSED           # refuse with FRIEND",
                        "onFailure: FAIL_SOMETIMES        # refuse with FRIEND"),
                "onFailure FAIL_SOMETIMES is not one of [FAIL_CLOSED, FAIL_OPEN, RETRY_LATER]");
    }

    @Test
    void anUnknownKeyFails() {   // a typo would otherwise fall back to the default quietly
        assertProblem(change("""
                    use: invite and accept (§5.9)
                    deadlineMs: 1000
                """, """
                    use: invite and accept (§5.9)
                    deadlinMs: 1000
                """), "unknown key deadlinMs");
        assertProblem(change("retry: {maxAttempts: 2}\n    onFailure: FAIL_CLOSED           # refuse with FRIEND",
                "retry: {maxAtempts: 2}\n    onFailure: FAIL_CLOSED           # refuse with FRIEND"),
                ".retry: unknown key maxAtempts");
    }

    @Test
    void anUnknownStatusCodeFails() {
        assertProblem(change("onlyFor: [UNAVAILABLE]", "onlyFor: [UNAVAIL]"),
                "defaults.retry.onlyFor: UNAVAIL is not a gRPC error status");
        assertProblem(change("onlyFor: [UNAVAILABLE]", "onlyFor: [OK]"), "OK is not a gRPC error status");
    }

    @Test
    void aNumberOutOfRangeFails() {
        assertProblem(change("""
                    use: invite and accept (§5.9)
                    deadlineMs: 1000
                """, """
                    use: invite and accept (§5.9)
                    deadlineMs: 0
                """), "deadlineMs must be a whole number >= 1, not 0");
        assertProblem(change("maxAttempts: 2                 # 1 retry", "maxAttempts: 0"),
                "defaults.retry.maxAttempts must be a whole number >= 1, not 0");
        assertProblem(change("openForSec: 30", "openForSec: thirty"),
                "openForSec must be a whole number >= 1, not thirty");
        assertProblem(change("jitter: true", "jitter: sometimes"), "jitter must be true or false");
    }

    @Test
    void theSameCallerAndMethodTwiceFails() {
        String listVideos = "\n    method: sparta.video.v1.VideoSyncService/ListVideosForSync";
        assertProblem(change("caller: [engagement, chat]" + listVideos, "caller: [engagement, chat, chat]"
                + listVideos), "caller chat has a policy for this method already");
    }

    @Test
    void graphqlOrABadNameAsACallerFails() {
        assertProblem(change("  - caller: chat\n    method: " + ARE_FRIENDS, "  - caller: graphql\n    method: "
                + ARE_FRIENDS), "graphql's limits are under graphql-to-services");
        assertProblem(change("  - caller: chat\n    method: " + ARE_FRIENDS, "  - caller: Chat!\n    method: "
                + ARE_FRIENDS), "caller Chat! is not a service name");
    }

    @Test
    void aKeyGivenTwiceInTheYamlFails() {
        assertThatThrownBy(() -> ClientPolicies.parse(change("  deadlineMs: 1000                 # every call",
                "  deadlineMs: 1000\n  deadlineMs: 2000                 # every call"), Map.of()))
                .hasMessageContaining("client-policies.yaml is not valid YAML")
                .hasMessageContaining("deadlineMs");
    }

    @Test
    void everyProblemIsReportedAtOnce() {
        String twoMistakes = change("method: " + ARE_FRIENDS, "method: sparta.engagement.v1.FriendService/AreFriend")
                .replace("onFailure: RETRY_LATER           # leave the event", "onFailure: LATER # leave the event");

        assertThatThrownBy(() -> ClientPolicies.parse(twoMistakes, Map.of()))
                .hasMessageStartingWith("client-policies.yaml has 2 problem(s):")
                .hasMessageContaining("AreFriend is not in the protos")
                .hasMessageContaining("onFailure LATER is not one of");
    }

    @Test
    void aMistakeInTheDefaultsIsReportedOnceNotForEveryEntry() {
        // every entry and GraphQL kind inherits onlyFor: it is still one problem
        assertProblem(change("onlyFor: [UNAVAILABLE]", "onlyFor: [UNAVAIL]"),
                "defaults.retry.onlyFor: UNAVAIL is not a gRPC error status");
    }

    @Test
    void theDescriptorSetHasEveryMethodOfTheProtos() {
        assertThat(ClientPolicies.knownMethods()).contains(ARE_FRIENDS, LIST_ACCOUNTS,
                "sparta.video.v1.VideoLookupService/HasActiveUpload");
        assertThat(ClientPolicies.knownMethods()).allMatch(m -> m.matches("sparta\\.[a-z]+\\.v1\\.\\w+Service/\\w+"));
    }

    private static void assertProblem(String file, String problem) {
        assertThatThrownBy(() -> ClientPolicies.parse(file, Map.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("client-policies.yaml has 1 problem(s)")
                .hasMessageContaining(problem);
    }

    /** The real file with one text changed: the text must be in it exactly once. */
    private static String change(String from, String to) {
        String file = realFile();
        assertThat(file.split(java.util.regex.Pattern.quote(from), -1)).as("'" + from + "' once in the file")
                .hasSize(2);
        return file.replace(from, to);
    }

    private static String realFile() {
        try (InputStream in = ClientPolicies.class.getClassLoader()
                .getResourceAsStream(ClientPolicies.POLICIES_RESOURCE)) {
            assertThat(in).as(ClientPolicies.POLICIES_RESOURCE).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
