package com.sparta.platform.grpc.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.ListenableFuture;
import com.sparta.contracts.engagement.v1.AreFriendsRequest;
import com.sparta.contracts.engagement.v1.AreFriendsResponse;
import com.sparta.contracts.engagement.v1.FriendServiceGrpc;
import com.sparta.contracts.engagement.v1.ListSubscribersRequest;
import com.sparta.contracts.engagement.v1.SubscribedChannelsResponse;
import com.sparta.contracts.engagement.v1.SubscriptionLookupServiceGrpc;
import com.sparta.contracts.engagement.v1.UserRequest;
import com.sparta.contracts.test.GrpcStub;
import com.sparta.contracts.video.v1.VideoServiceGrpc;
import com.sparta.platform.grpc.client.ClientPolicies.GraphqlCall;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** GrpcClients (CON-02 AC-3, AC-4, AC-5): the real policies, calls to a GrpcStub of the target. */
class GrpcClientsTest {

    private final GrpcStub friends = GrpcStub.of(FriendServiceGrpc.class);
    private final GrpcStub subscriptions = GrpcStub.of(SubscriptionLookupServiceGrpc.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final List<GrpcClients> opened = new ArrayList<>();

    @AfterEach
    void close() {
        opened.forEach(GrpcClients::close);
        friends.close();
        subscriptions.close();
    }

    @Test
    void aCallGoesThroughToTheTarget() {
        friends.answer(FriendServiceGrpc.getAreFriendsMethod(), req -> friendsReply(req.getUserB().equals("bob")));

        assertThat(chatFriends().areFriends(ask("alice", "bob")).getFriends()).isTrue();
        assertThat(friends.calls()).hasSize(1);
    }

    @Test
    void aClientWithNoPolicyForAnyMethodOfItsServiceFailsWhenBuilt() {   // AC-3
        GrpcClients chat = clients("chat", Map.of());

        assertThatThrownBy(() -> chat.get(VideoServiceGrpc.VideoServiceBlockingStub.class))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no policy in client-policies.yaml for caller chat")
                .hasMessageContaining("sparta.video.v1.VideoService");
    }

    @Test
    void aMethodWithoutAPolicyFailsAtOnceNamingIt() {
        // video may call GetSubscribedChannels, not ListSubscribers (that is notification's)
        var lookup = clients("video", Map.of()).get(SubscriptionLookupServiceGrpc.SubscriptionLookupServiceBlockingStub.class);

        assertThatThrownBy(() -> lookup.listSubscribers(ListSubscribersRequest.getDefaultInstance()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("caller video")
                .hasMessageContaining("sparta.engagement.v1.SubscriptionLookupService/ListSubscribers");
        assertThat(subscriptions.calls()).isEmpty();
    }

    @Test
    void aSlowTargetEndsAtThePolicysDeadline() {   // AC-4: 2 s delay, deadline 1 s
        friends.answer(FriendServiceGrpc.getAreFriendsMethod(), req -> friendsReply(true))
                .delay(FriendServiceGrpc.getAreFriendsMethod(), Duration.ofSeconds(2));

        long start = System.nanoTime();
        Status.Code code = code(() -> chatFriends().areFriends(ask("alice", "bob")));
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        assertThat(code).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
        assertThat(took).isBetween(Duration.ofMillis(900), Duration.ofMillis(1800));
        assertThat(friends.calls()).hasSize(1);   // DEADLINE_EXCEEDED is never retried
    }

    @Test
    void aShorterDeadlineOfTheCallerOrTheIncomingRequestWins() throws Exception {
        friends.answer(FriendServiceGrpc.getAreFriendsMethod(), req -> friendsReply(true))
                .delay(FriendServiceGrpc.getAreFriendsMethod(), Duration.ofSeconds(2));

        long start = System.nanoTime();
        assertThat(code(() -> chatFriends().withDeadlineAfter(200, TimeUnit.MILLISECONDS)
                .areFriends(ask("alice", "bob")))).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(800));

        // A request that came in with 200 ms left: the inner call doesn't outlive it.
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        Context.CancellableContext incoming = Context.current().withDeadlineAfter(200, TimeUnit.MILLISECONDS, timer);
        long inner = System.nanoTime();
        Status.Code code = incoming.call(() -> code(() -> chatFriends().areFriends(ask("alice", "bob"))));
        incoming.cancel(null);
        timer.shutdownNow();
        assertThat(code).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
        assertThat(Duration.ofNanos(System.nanoTime() - inner)).isLessThan(Duration.ofMillis(800));
    }

    @Test
    void unavailableIsTriedOnceMoreThenAnswered() {
        friends.answer(FriendServiceGrpc.getAreFriendsMethod(), req -> friendsReply(true))
                .failNext(FriendServiceGrpc.getAreFriendsMethod(), Status.Code.UNAVAILABLE, 1);

        assertThat(chatFriends().areFriends(ask("alice", "bob")).getFriends()).isTrue();
        assertThat(friends.calls()).hasSize(2);
    }

    @Test
    void attemptsStopAtThePolicysMaximum() {   // chat → AreFriends: maxAttempts 2
        friends.fail(FriendServiceGrpc.getAreFriendsMethod(), Status.Code.UNAVAILABLE);

        assertThat(code(() -> chatFriends().areFriends(ask("alice", "bob")))).isEqualTo(Status.Code.UNAVAILABLE);
        assertThat(friends.calls()).hasSize(2);
    }

    @Test
    void anotherErrorIsNotRetried() {
        friends.fail(FriendServiceGrpc.getAreFriendsMethod(), Status.Code.INTERNAL);

        assertThat(code(() -> chatFriends().areFriends(ask("alice", "bob")))).isEqualTo(Status.Code.INTERNAL);
        assertThat(friends.calls()).hasSize(1);
    }

    @Test
    void fiveFailuresInARowOpenTheBreakerAndTheSixthCallIsRefusedWithoutACall() {   // AC-5
        // video → GetSubscribedChannels: maxAttempts 1, so one call is one attempt
        subscriptions.fail(SubscriptionLookupServiceGrpc.getGetSubscribedChannelsMethod(), Status.Code.UNAVAILABLE);
        var lookup = videoLookup(Map.of());

        for (int i = 0; i < 5; i++) {
            assertThat(code(() -> lookup.getSubscribedChannels(user()))).isEqualTo(Status.Code.UNAVAILABLE);
        }
        assertThat(breakerState("video", "engagement")).isEqualTo(1);

        StatusRuntimeException sixth = catchStatus(() -> lookup.getSubscribedChannels(user()));
        assertThat(sixth.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
        assertThat(sixth.getStatus().getDescription()).contains("circuit breaker of engagement is open");
        assertThat(subscriptions.calls()).hasSize(5);   // no network call
    }

    @Test
    void retriesCountTooAndEveryClientOfTheTargetSharesItsBreaker() throws Exception {
        friends.fail(FriendServiceGrpc.getAreFriendsMethod(), Status.Code.UNAVAILABLE);
        GrpcClients chat = clients("chat", Map.of());
        var blocking = chat.get(FriendServiceGrpc.FriendServiceBlockingStub.class);

        // 2 attempts each: failures 1-2, 3-4, then 5 opens it and the third call's retry is refused
        for (int i = 0; i < 3; i++) {
            assertThat(code(() -> blocking.areFriends(ask("a", "b")))).isEqualTo(Status.Code.UNAVAILABLE);
        }
        assertThat(friends.calls()).hasSize(5);
        assertThat(breakerState("chat", "engagement")).isEqualTo(1);

        var future = chat.get(FriendServiceGrpc.FriendServiceFutureStub.class);
        assertThatThrownBy(() -> future.areFriends(ask("a", "b")).get())
                .cause().hasMessageContaining("circuit breaker of engagement is open");
        assertThat(friends.calls()).hasSize(5);
        assertThat(meters.find(GrpcClients.BREAKER_STATE).tag("caller", "chat").tag("target", "video").gauge())
                .isNull();   // another target has its own, made when first used
    }

    @Test
    void businessErrorsDontOpenTheBreaker() {
        subscriptions.fail(SubscriptionLookupServiceGrpc.getGetSubscribedChannelsMethod(), Status.Code.NOT_FOUND);
        var lookup = videoLookup(Map.of());

        for (int i = 0; i < 10; i++) {
            assertThat(code(() -> lookup.getSubscribedChannels(user()))).isEqualTo(Status.Code.NOT_FOUND);
        }
        assertThat(subscriptions.calls()).hasSize(10);
        assertThat(breakerState("video", "engagement")).isZero();
    }

    @Test
    void afterOpenForOneTestCallClosesTheBreakerAgain() throws InterruptedException {
        subscriptions.failNext(SubscriptionLookupServiceGrpc.getGetSubscribedChannelsMethod(), Status.Code.UNAVAILABLE, 5)
                .answer(SubscriptionLookupServiceGrpc.getGetSubscribedChannelsMethod(),
                        req -> SubscribedChannelsResponse.newBuilder().addChannelIds("c1").build());
        var lookup = videoLookup(Map.of("shared.grpc.breaker.open-sec", "1"));
        for (int i = 0; i < 5; i++) {
            code(() -> lookup.getSubscribedChannels(user()));
        }
        assertThat(breakerState("video", "engagement")).isEqualTo(1);

        Thread.sleep(1100);

        assertThat(lookup.getSubscribedChannels(user()).getChannelIdsList()).containsExactly("c1");
        assertThat(breakerState("video", "engagement")).isZero();
    }

    @Test
    void callsOverTheBulkheadAreRefusedAtOnce() throws Exception {
        friends.answer(FriendServiceGrpc.getAreFriendsMethod(), req -> friendsReply(true))
                .delay(FriendServiceGrpc.getAreFriendsMethod(), Duration.ofMillis(400));
        var chat = clients("chat", Map.of("shared.grpc.bulkhead.max-concurrent", "2"))
                .get(FriendServiceGrpc.FriendServiceFutureStub.class);

        ListenableFuture<AreFriendsResponse> first = chat.areFriends(ask("a", "b"));
        ListenableFuture<AreFriendsResponse> second = chat.areFriends(ask("a", "c"));
        ListenableFuture<AreFriendsResponse> third = chat.areFriends(ask("a", "d"));

        assertThatThrownBy(third::get).isInstanceOf(ExecutionException.class)
                .cause().isInstanceOfSatisfying(StatusRuntimeException.class, e -> {
                    assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
                    assertThat(e.getStatus().getDescription()).contains("bulkhead of engagement is full");
                });
        assertThat(first.get().getFriends()).isTrue();
        assertThat(second.get().getFriends()).isTrue();
        assertThat(chat.areFriends(ask("a", "e")).get().getFriends()).isTrue();   // freed again
    }

    @Test
    void graphqlCallsWithTheLimitsOfItsKindOfCall() {
        friends.answer(FriendServiceGrpc.getAreFriendsMethod(), req -> friendsReply(true))
                .delay(FriendServiceGrpc.getAreFriendsMethod(), Duration.ofMillis(1500));
        var graphql = clients("graphql", Map.of()).get(FriendServiceGrpc.FriendServiceBlockingStub.class);

        assertThatThrownBy(() -> graphql.areFriends(ask("a", "b"))).hasMessageContaining("needs its kind");
        // a query waits 2 s, a cross-service field 1 s
        assertThat(graphql.withOption(GrpcClients.GRAPHQL_CALL, GraphqlCall.QUERY).areFriends(ask("a", "b"))
                .getFriends()).isTrue();
        assertThat(code(() -> graphql.withOption(GrpcClients.GRAPHQL_CALL, GraphqlCall.CROSS_SERVICE_FIELD)
                .areFriends(ask("a", "b")))).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
    }

    @Test
    void aClassThatIsNotAGeneratedStubIsRefused() {
        assertThatThrownBy(() -> GrpcClients.targetOf("other.Service")).hasMessageContaining("not a SPARTA service");
        assertThatThrownBy(() -> new GrpcClients(" ", ClientPolicies.load(), t -> friends.channel(), meters))
                .hasMessageContaining("OTEL_SERVICE_NAME");
    }

    private FriendServiceGrpc.FriendServiceBlockingStub chatFriends() {
        return clients("chat", Map.of()).get(FriendServiceGrpc.FriendServiceBlockingStub.class);
    }

    private SubscriptionLookupServiceGrpc.SubscriptionLookupServiceBlockingStub videoLookup(Map<String, String> settings) {
        return clients("video", settings).get(SubscriptionLookupServiceGrpc.SubscriptionLookupServiceBlockingStub.class);
    }

    private GrpcClients clients(String caller, Map<String, String> settings) {
        GrpcClients clients = new GrpcClients(caller, ClientPolicies.load(settings), target -> switch (target) {
            case "engagement" -> serviceOfEngagement();
            default -> throw new IllegalArgumentException("no stub for " + target);
        }, meters);
        opened.add(clients);
        return clients;
    }

    /** FriendService and SubscriptionLookupService are both engagement's: one channel each stub, by method. */
    private io.grpc.Channel serviceOfEngagement() {
        return new io.grpc.Channel() {
            @Override
            public <Q, R> io.grpc.ClientCall<Q, R> newCall(io.grpc.MethodDescriptor<Q, R> method,
                                                           io.grpc.CallOptions options) {
                GrpcStub stub = method.getServiceName().endsWith("FriendService") ? friends : subscriptions;
                return stub.channel().newCall(method, options);
            }

            @Override
            public String authority() {
                return "engagement";
            }
        };
    }

    private double breakerState(String caller, String target) {
        return meters.get(GrpcClients.BREAKER_STATE).tag("caller", caller).tag("target", target).gauge().value();
    }

    private static AreFriendsRequest ask(String a, String b) {
        return AreFriendsRequest.newBuilder().setUserA(a).setUserB(b).build();
    }

    private static UserRequest user() {
        return UserRequest.newBuilder().setUserId("u1").build();
    }

    private static AreFriendsResponse friendsReply(boolean friends) {
        return AreFriendsResponse.newBuilder().setFriends(friends).build();
    }

    private static StatusRuntimeException catchStatus(Runnable call) {
        try {
            call.run();
        } catch (StatusRuntimeException e) {
            return e;
        }
        throw new AssertionError("the call did not fail");
    }

    private static Status.Code code(Runnable call) {
        return catchStatus(call).getStatus().getCode();
    }
}
