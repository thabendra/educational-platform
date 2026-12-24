package com.sparta.platform.grpc.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.sparta.contracts.engagement.v1.AreFriendsRequest;
import com.sparta.contracts.engagement.v1.AreFriendsResponse;
import com.sparta.contracts.engagement.v1.FriendServiceGrpc;
import com.sparta.contracts.test.GrpcStub;
import com.sparta.platform.core.grpc.CallerContext;
import io.grpc.Metadata;
import io.grpc.stub.MetadataUtils;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

/** The headers of every call of GrpcClients (CON-02, A-14, AC-7). */
class CallerMetadataTest {

    private static final String ALICE = "0190f5c2-1d2e-7a3b-8c4d-5e6f7a8b9c0d";
    private static final String R1 = "0190f5c2-0000-7000-8000-000000000001";
    private static final String R2 = "0190f5c2-0000-7000-8000-000000000002";

    private final GrpcStub engagement = GrpcStub.of(FriendServiceGrpc.class)
            .answer(FriendServiceGrpc.getAreFriendsMethod(), req -> AreFriendsResponse.getDefaultInstance());

    @AfterEach
    void close() {
        MDC.clear();
        engagement.close();
    }

    @Test
    void graphqlSendsTheUserItActsForAndTheRequestId() {
        try (GrpcClients graphql = clients("graphql")) {
            var friends = graphql.get(FriendServiceGrpc.FriendServiceBlockingStub.class)
                    .withOption(GrpcClients.GRAPHQL_CALL, ClientPolicies.GraphqlCall.QUERY);

            CallerContext.of(ALICE, "VENDOR", R1).run(() -> friends.areFriends(ask()));
        }

        Metadata sent = engagement.calls().get(0).headers();
        assertThat(sent.get(CallerContext.USER_ID)).isEqualTo(ALICE);
        assertThat(sent.get(CallerContext.USER_ROLE)).isEqualTo("VENDOR");
        assertThat(sent.get(CallerContext.REQUEST_ID)).isEqualTo(R1);
    }

    @Test
    void aServicePassesTheRequestIdOnButNeverTheUser() {   // GraphQL → Chat → Engagement: one request id
        try (GrpcClients chat = clients("chat")) {
            var friends = chat.get(FriendServiceGrpc.FriendServiceBlockingStub.class);

            // As while Chat serves GraphQL's call: its CallerContext has the user and R1.
            CallerContext.of(ALICE, "VENDOR", R1).run(() -> friends.areFriends(ask()));
        }

        Metadata sent = engagement.calls().get(0).headers();
        assertThat(sent.get(CallerContext.REQUEST_ID)).isEqualTo(R1);
        assertThat(sent.get(CallerContext.USER_ID)).isNull();
        assertThat(sent.get(CallerContext.USER_ROLE)).isNull();
    }

    @Test
    void aUserAServiceSetsItselfIsRemoved() {   // the threat "a pod fakes x-user-id"
        Metadata faked = new Metadata();
        faked.put(CallerContext.USER_ID, ALICE);
        faked.put(CallerContext.USER_ROLE, "ADMIN");
        try (GrpcClients chat = clients("chat")) {
            chat.get(FriendServiceGrpc.FriendServiceBlockingStub.class)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(faked))
                    .areFriends(ask());
        }

        Metadata sent = engagement.calls().get(0).headers();
        assertThat(sent.get(CallerContext.USER_ID)).isNull();
        assertThat(sent.get(CallerContext.USER_ROLE)).isNull();
    }

    @Test
    void outsideACallTheRequestIdOfTheLogContextIsSent() {   // an HTTP request (PLT-01) or a job
        MDC.put(CallerContext.MDC_REQUEST_ID, R2);
        try (GrpcClients chat = clients("chat")) {
            chat.get(FriendServiceGrpc.FriendServiceBlockingStub.class).areFriends(ask());
        }

        assertThat(engagement.calls().get(0).headers().get(CallerContext.REQUEST_ID)).isEqualTo(R2);
    }

    @Test
    void withNoRequestIdNoneIsSentAndTheServerMakesOne() {
        MDC.put(CallerContext.MDC_REQUEST_ID, "not-a-uuid");
        try (GrpcClients chat = clients("chat")) {
            chat.get(FriendServiceGrpc.FriendServiceBlockingStub.class).areFriends(ask());
        }

        assertThat(engagement.calls().get(0).headers().get(CallerContext.REQUEST_ID)).isNull();
    }

    @Test
    void everyAttemptCarriesTheHeaders() {
        engagement.failNext(FriendServiceGrpc.getAreFriendsMethod(), io.grpc.Status.Code.UNAVAILABLE, 1);
        try (GrpcClients chat = clients("chat")) {
            var friends = chat.get(FriendServiceGrpc.FriendServiceBlockingStub.class);
            CallerContext.of(null, null, R1).run(() -> friends.areFriends(ask()));
        }

        assertThat(engagement.calls()).hasSize(2)
                .allSatisfy(call -> assertThat(call.headers().get(CallerContext.REQUEST_ID)).isEqualTo(R1));
    }

    private GrpcClients clients(String caller) {
        return new GrpcClients(caller, ClientPolicies.load(), target -> engagement.channel(), new SimpleMeterRegistry());
    }

    private static AreFriendsRequest ask() {
        return AreFriendsRequest.newBuilder().setUserA("a").setUserB("b").build();
    }
}
