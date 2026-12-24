package com.sparta.platform.grpc.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sparta.contracts.engagement.v1.AreFriendsRequest;
import com.sparta.contracts.engagement.v1.AreFriendsResponse;
import com.sparta.contracts.engagement.v1.FriendServiceGrpc;
import com.sparta.contracts.test.GrpcStub;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.GrpcErrorMapper;
import com.sparta.platform.core.error.SpartaException;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** GrpcClients.call (CON-02 AC-6): the caller gets the SPARTA error the server threw, as it threw it. */
class GrpcClientsCallTest {

    private final GrpcStub engagement = GrpcStub.of(FriendServiceGrpc.class);
    private final GrpcClients chat = new GrpcClients("chat", ClientPolicies.load(), t -> engagement.channel(),
            new SimpleMeterRegistry());
    private final FriendServiceGrpc.FriendServiceBlockingStub friends =
            chat.get(FriendServiceGrpc.FriendServiceBlockingStub.class);

    /** As the starter does at start: the stub's first SPARTA error would otherwise take longer than 1 s. */
    @BeforeAll
    static void warmUp() {
        GrpcErrorMapper.warmUp();
    }

    @AfterEach
    void close() {
        chat.close();
        engagement.close();
    }

    @Test
    void aServersSpartaErrorArrivesWithItsCodeFieldAndDetails() {   // AC-6
        engagement.fail(FriendServiceGrpc.getAreFriendsMethod(),
                new SpartaException(ErrorCode.FIELD_INVALID, "userB", Map.of("reason", "blank")));

        assertThatThrownBy(() -> GrpcClients.call(() -> friends.areFriends(ask())))
                .isInstanceOfSatisfying(SpartaException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.FIELD_INVALID);
                    assertThat(e.field()).isEqualTo("userB");
                    assertThat(e.details()).containsEntry("reason", "blank");
                    assertThat(e.getCause()).isInstanceOf(StatusRuntimeException.class);
                });
    }

    @Test
    void forbiddenStaysForbidden() {   // AC-6's case: GraphQL gets FORBIDDEN
        engagement.fail(FriendServiceGrpc.getAreFriendsMethod(), new SpartaException(ErrorCode.FORBIDDEN));

        assertThatThrownBy(() -> GrpcClients.call(() -> friends.areFriends(ask())))
                .isInstanceOfSatisfying(SpartaException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.FORBIDDEN));
    }

    @Test
    void anOutageIsServiceUnavailable() {
        engagement.fail(FriendServiceGrpc.getAreFriendsMethod(), Status.Code.UNAVAILABLE);

        assertThatThrownBy(() -> GrpcClients.call(() -> friends.areFriends(ask())))
                .isInstanceOfSatisfying(SpartaException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE));
    }

    @Test
    void aSuccessGivesTheReply() {
        engagement.answer(FriendServiceGrpc.getAreFriendsMethod(),
                req -> AreFriendsResponse.newBuilder().setFriends(true).build());

        assertThat(GrpcClients.call(() -> friends.areFriends(ask())).getFriends()).isTrue();
    }

    @Test
    void anotherExceptionPassesUnchanged() {
        IllegalStateException bug = new IllegalStateException("not a call");

        assertThatThrownBy(() -> GrpcClients.call(() -> {
            throw bug;
        })).isSameAs(bug);
    }

    private static AreFriendsRequest ask() {
        return AreFriendsRequest.newBuilder().setUserA("a").setUserB("b").build();
    }
}
