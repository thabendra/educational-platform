package com.sparta.platform.grpc.client;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sparta.contracts.engagement.v1.AreFriendsRequest;
import com.sparta.contracts.engagement.v1.AreFriendsResponse;
import com.sparta.contracts.engagement.v1.FriendServiceGrpc;
import com.sparta.contracts.test.GrpcStub;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.GrpcErrorMapper;
import com.sparta.platform.core.error.SpartaException;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/** grpc.call_failed (CON-02 observability): one WARN per failed call, what identifies it, never the bodies. */
class GrpcCallFailedLogTest {

    private static final String SECRET = "user-b-that-must-not-be-logged";

    private final GrpcStub engagement = GrpcStub.of(FriendServiceGrpc.class);
    private final GrpcClients clients = new GrpcClients("chat", ClientPolicies.load(), t -> engagement.channel(),
            new SimpleMeterRegistry());
    private final Logger logger = (Logger) LoggerFactory.getLogger(GuardedCall.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    /**
     * The first SPARTA error of a JVM loads the error catalogue and the JSON mapper, which can take longer than
     * chat's 1 s deadline in a cold test JVM: done once here, so the test measures the call, not the class loading.
     */
    @BeforeAll
    static void warmUpTheErrorMapper() {
        GrpcErrorMapper.toStatus(new SpartaException(ErrorCode.FORBIDDEN));
    }

    @BeforeEach
    void listen() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void close() {
        logger.detachAppender(logs);
        clients.close();
        engagement.close();
    }

    @Test
    void aFailedCallIsLoggedOnceWithItsCodeAndRequestIdButNotItsRequest() {
        engagement.fail(FriendServiceGrpc.getAreFriendsMethod(), new SpartaException(ErrorCode.FORBIDDEN));
        Metadata headers = new Metadata();
        headers.put(GuardedCall.REQUEST_ID, "r-7");
        var friends = clients.get(FriendServiceGrpc.FriendServiceBlockingStub.class)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));

        try {
            friends.areFriends(AreFriendsRequest.newBuilder().setUserA("a").setUserB(SECRET).build());
        } catch (StatusRuntimeException expected) {
            assertThat(expected.getStatus().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
        }

        assertThat(logs.list).hasSize(1);
        ILoggingEvent event = logs.list.get(0);
        assertThat(event.getLevel()).hasToString("WARN");
        assertThat(event.getFormattedMessage()).isEqualTo("grpc.call_failed");
        Map<String, Object> fields = event.getKeyValuePairs().stream()
                .collect(Collectors.toMap(kv -> kv.key, kv -> String.valueOf(kv.value)));
        assertThat(fields).containsEntry("event", "grpc.call_failed")
                .containsEntry("caller", "chat")
                .containsEntry("target", "engagement")
                .containsEntry("method", "sparta.engagement.v1.FriendService/AreFriends")
                .containsEntry("status", "PERMISSION_DENIED")
                .containsEntry("errorCode", "FORBIDDEN")
                .containsEntry("requestId", "r-7")
                .containsKey("durationMs");
        assertThat(fields.toString()).doesNotContain(SECRET);
    }

    @Test
    void aRefusalWithoutACallIsLoggedAsServiceUnavailable() {
        engagement.fail(FriendServiceGrpc.getAreFriendsMethod(), Status.Code.UNAVAILABLE);
        var friends = clients.get(FriendServiceGrpc.FriendServiceBlockingStub.class);
        for (int i = 0; i < 4; i++) {   // 2 attempts each: the breaker opens during the third call
            try {
                friends.areFriends(AreFriendsRequest.getDefaultInstance());
            } catch (StatusRuntimeException expected) {
                // logged
            }
        }

        assertThat(logs.list).hasSize(4);   // one per call, not per attempt
        assertThat(logs.list.get(3).getKeyValuePairs()).anySatisfy(kv -> {
            assertThat(kv.key).isEqualTo("errorCode");
            assertThat(kv.value).isEqualTo("SERVICE_UNAVAILABLE");
        });
    }

    @Test
    void aSuccessfulCallIsNotLogged() {
        engagement.answer(FriendServiceGrpc.getAreFriendsMethod(), req -> AreFriendsResponse.getDefaultInstance());

        clients.get(FriendServiceGrpc.FriendServiceBlockingStub.class).areFriends(AreFriendsRequest.getDefaultInstance());

        assertThat(logs.list).isEmpty();
    }
}
