package com.sparta.contracts.test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.sparta.contracts.engagement.v1.AreFriendsRequest;
import com.sparta.contracts.engagement.v1.AreFriendsResponse;
import com.sparta.contracts.engagement.v1.FriendServiceGrpc;
import com.sparta.contracts.video.v1.VideoLookupServiceGrpc;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.GrpcErrorMapper;
import com.sparta.platform.core.error.SpartaException;

import io.grpc.ClientInterceptors;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;

/** GrpcStub (CON-02): real calls through the generated FriendService client against the stub. */
class GrpcStubTest {

    private static final MethodDescriptor<AreFriendsRequest, AreFriendsResponse> ARE_FRIENDS =
            FriendServiceGrpc.getAreFriendsMethod();
    private static final Metadata.Key<String> REQUEST_ID = Metadata.Key.of("x-request-id",
            Metadata.ASCII_STRING_MARSHALLER);

    private final GrpcStub stub = GrpcStub.of(FriendServiceGrpc.class);

    @AfterEach
    void close() {
        stub.close();
    }

    @Test
    void itAnswersFromTheRequest() {
        stub.answer(ARE_FRIENDS, request -> reply(request.getUserB().equals("bob")));

        assertThat(client().areFriends(ask("alice", "bob")).getFriends()).isTrue();
        assertThat(client().areFriends(ask("alice", "eve")).getFriends()).isFalse();
    }

    @Test
    void aMethodCanBeNamedAndAWrongNameSaysWhichExist() {
        stub.answer("AreFriends", request -> reply(((AreFriendsRequest) request).getUserA().equals("alice")));

        assertThat(client().areFriends(ask("alice", "bob")).getFriends()).isTrue();
        assertThatThrownBy(() -> stub.answer("AreFriend", request -> reply(true)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sparta.engagement.v1.FriendService has no method AreFriend")
                .hasMessageContaining("AreFriends");
    }

    @Test
    void aMethodOfAnotherServiceIsRefused() {
        assertThatThrownBy(() -> stub.fail(VideoLookupServiceGrpc.getGetVideoSummaryMethod(), Status.Code.INTERNAL))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("is not a method of sparta.engagement.v1.FriendService");
    }

    @Test
    void aClassThatIsNotAGrpcClassIsRefused() {
        assertThatThrownBy(() -> GrpcStub.of(String.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("java.lang.String is not a generated *Grpc class");
    }

    @Test
    void anAnswerOfTheWrongTypeFailsTheCallSayingSo() {
        stub.answer("AreFriends", request -> request);   // the request, not an AreFriendsResponse

        assertThatThrownBy(() -> client().areFriends(ask("alice", "bob")))
                .isInstanceOfSatisfying(StatusRuntimeException.class, e -> {
                    assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
                    assertThat(e.getStatus().getDescription()).contains("AreFriendsRequest, not a")
                            .contains("AreFriendsResponse");
                });
    }

    @Test
    void itFailsWithAStatus() {
        stub.fail(ARE_FRIENDS, Status.Code.UNAVAILABLE);

        assertThat(code(() -> client().areFriends(ask("alice", "bob")))).isEqualTo(Status.Code.UNAVAILABLE);
        assertThatThrownBy(() -> stub.fail(ARE_FRIENDS, Status.Code.OK)).hasMessageContaining("OK is not a failure");
    }

    @Test
    void aSpartaErrorArrivesWithItsCodeFieldAndDetails() {
        stub.fail(ARE_FRIENDS, new SpartaException(ErrorCode.FORBIDDEN));
        stub.fail("AreFriends", new SpartaException(ErrorCode.FIELD_INVALID, "userB", Map.of("reason", "blank")));

        StatusRuntimeException sent = catchStatus(() -> client().areFriends(ask("alice", "")));
        assertThat(sent.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
        SpartaException received = GrpcErrorMapper.toException(sent);
        assertThat(received.code()).isEqualTo(ErrorCode.FIELD_INVALID);
        assertThat(received.field()).isEqualTo("userB");
        assertThat(received.details()).containsEntry("reason", "blank");
    }

    @Test
    void aSpartaErrorThrownByAnAnswerIsSentTheSameWay() {
        stub.answer(ARE_FRIENDS, request -> {
            throw new SpartaException(ErrorCode.FORBIDDEN);
        });

        StatusRuntimeException sent = catchStatus(() -> client().areFriends(ask("alice", "bob")));
        assertThat(sent.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(GrpcErrorMapper.toException(sent).code()).isEqualTo(ErrorCode.FORBIDDEN);
    }

    @Test
    void anotherExceptionFromAnAnswerIsAnInternalErrorNamingIt() {
        stub.answer(ARE_FRIENDS, request -> {
            throw new IllegalStateException("boom");
        });

        StatusRuntimeException sent = catchStatus(() -> client().areFriends(ask("alice", "bob")));
        assertThat(sent.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
        assertThat(sent.getStatus().getDescription()).contains("threw java.lang.IllegalStateException: boom");
    }

    @Test
    void failNextFailsThatManyCallsThenAnswers() {   // AC-5's stub: UNAVAILABLE 5 times in a row
        stub.answer(ARE_FRIENDS, request -> reply(true)).failNext(ARE_FRIENDS, Status.Code.UNAVAILABLE, 5);

        for (int i = 0; i < 5; i++) {
            assertThat(code(() -> client().areFriends(ask("alice", "bob")))).isEqualTo(Status.Code.UNAVAILABLE);
        }
        assertThat(client().areFriends(ask("alice", "bob")).getFriends()).isTrue();
        assertThatThrownBy(() -> stub.failNext(ARE_FRIENDS, Status.Code.UNAVAILABLE, 0))
                .hasMessageContaining("times >= 1");
    }

    @Test
    void aDelayPastTheDeadlineEndsAtTheDeadline() {   // AC-4's stub: 2 s on AreFriends, deadline 1 s
        stub.answer(ARE_FRIENDS, request -> reply(true)).delay(ARE_FRIENDS, Duration.ofSeconds(2));

        long start = System.nanoTime();
        Status.Code code = code(() -> client().withDeadlineAfter(300, TimeUnit.MILLISECONDS)
                .areFriends(ask("alice", "bob")));
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        assertThat(code).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
        assertThat(took).isBetween(Duration.ofMillis(250), Duration.ofMillis(1500));   // the deadline, not the 2 s
    }

    @Test
    void aShortDelayStillAnswers() {
        stub.answer("AreFriends", request -> reply(true)).delay("AreFriends", Duration.ofMillis(50));

        assertThat(client().withDeadlineAfter(2, TimeUnit.SECONDS).areFriends(ask("alice", "bob")).getFriends())
                .isTrue();
        assertThatThrownBy(() -> stub.delay(ARE_FRIENDS, Duration.ofMillis(-1))).hasMessageContaining("negative");
    }

    @Test
    void aMethodNobodyProgrammedAnswersUnimplementedSayingSo() {
        StatusRuntimeException sent = catchStatus(() -> client().areFriends(ask("alice", "bob")));

        assertThat(sent.getStatus().getCode()).isEqualTo(Status.Code.UNIMPLEMENTED);
        assertThat(sent.getStatus().getDescription())
                .contains("no answer for sparta.engagement.v1.FriendService/AreFriends");
        assertThat(stub.calls()).hasSize(1);   // still recorded
    }

    @Test
    void everyCallIsRecordedWithItsRequestAndHeaders() {
        stub.answer(ARE_FRIENDS, request -> reply(true));
        Metadata headers = new Metadata();
        headers.put(REQUEST_ID, "r-42");
        FriendServiceGrpc.FriendServiceBlockingStub withHeaders = FriendServiceGrpc.newBlockingStub(
                ClientInterceptors.intercept(stub.channel(), MetadataUtils.newAttachHeadersInterceptor(headers)));

        withHeaders.areFriends(ask("alice", "bob"));
        client().areFriends(ask("carol", "dave"));

        assertThat(stub.requests(ARE_FRIENDS)).extracting(AreFriendsRequest::getUserA).containsExactly("alice", "carol");
        assertThat(stub.calls("AreFriends")).hasSize(2);
        assertThat(stub.calls(ARE_FRIENDS).get(0).method()).isEqualTo("sparta.engagement.v1.FriendService/AreFriends");
        assertThat(stub.calls(ARE_FRIENDS).get(0).headers().get(REQUEST_ID)).isEqualTo("r-42");
        assertThat(stub.calls(ARE_FRIENDS).get(1).headers().get(REQUEST_ID)).isNull();
    }

    @Test
    void afterCloseTheStubTakesNoCalls() {
        GrpcStub closed = GrpcStub.of(FriendServiceGrpc.class).answer(ARE_FRIENDS, request -> reply(true));
        String target = closed.target();
        closed.close();

        assertThat(closed.channel().isTerminated()).isTrue();
        assertThat(target).isNotBlank().isNotEqualTo(stub.target());   // each stub its own server
        assertThatThrownBy(() -> FriendServiceGrpc.newBlockingStub(closed.channel()).areFriends(ask("a", "b")))
                .isInstanceOf(StatusRuntimeException.class);
    }

    private FriendServiceGrpc.FriendServiceBlockingStub client() {
        return FriendServiceGrpc.newBlockingStub(stub.channel());
    }

    private static AreFriendsRequest ask(String a, String b) {
        return AreFriendsRequest.newBuilder().setUserA(a).setUserB(b).build();
    }

    private static AreFriendsResponse reply(boolean friends) {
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
