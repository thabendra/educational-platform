package com.sparta.platform.core.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import com.google.protobuf.Any;
import com.google.rpc.ErrorInfo;

import io.grpc.ManagedChannel;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusException;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCalls;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * GrpcErrorMapper both ways: every catalogue code survives toStatus → toException (one case per code),
 * and real in-memory gRPC calls for AC-8 and AC-9. The service is defined here by hand, so no .proto
 * file is needed: its one method takes and returns plain text.
 */
class GrpcErrorMapperTest {

    private static final SimpleMeterRegistry REGISTRY = new SimpleMeterRegistry();
    private static final String SERVER = "grpc-error-mapper-test";
    private static final MethodDescriptor<String, String> CALL = MethodDescriptor.<String, String>newBuilder()
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName("test.Errors/Call")
            .setRequestMarshaller(new Text())
            .setResponseMarshaller(new Text())
            .build();

    /** What the server method throws next; the server sends it the way the starter's handler does. */
    private static volatile Supplier<RuntimeException> nextError;
    private static Server server;
    private static ManagedChannel channel;

    @BeforeAll
    static void start() throws IOException {
        Metrics.addRegistry(REGISTRY);
        ServerServiceDefinition service = ServerServiceDefinition.builder("test.Errors")
                .addMethod(CALL, ServerCalls.asyncUnaryCall((request, reply) -> {
                    if (request.equals("slow")) {
                        sleep(2_000);
                        reply.onNext("late");
                        reply.onCompleted();
                        return;
                    }
                    RuntimeException e = nextError.get();
                    reply.onError(e instanceof SpartaException s ? GrpcErrorMapper.toStatus(s) : e);
                }))
                .build();
        server = InProcessServerBuilder.forName(SERVER).addService(service).build().start();
        channel = InProcessChannelBuilder.forName(SERVER).build();
    }

    @AfterAll
    static void stop() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        Metrics.removeRegistry(REGISTRY);
    }

    // ── every code ───────────────────────────────────────────────────────────

    @ParameterizedTest
    @EnumSource(ErrorCode.class)
    void everyCodeSurvivesTheTrip(ErrorCode code) {
        double before = count(code);
        var sent = new SpartaException(code, "field1", Map.of("retryAfterSec", 42, "title", "My trip"));

        StatusException status = GrpcErrorMapper.toStatus(sent);
        SpartaException back = GrpcErrorMapper.toException(
                new StatusRuntimeException(status.getStatus(), status.getTrailers()));

        assertThat(status.getStatus().getCode()).isEqualTo(code.grpcCode());
        assertThat(back.code()).isEqualTo(code);
        assertThat(back.field()).isEqualTo("field1");
        assertThat(back.details()).isEqualTo(Map.of("retryAfterSec", 42, "title", "My trip"));
        assertThat(count(code)).isEqualTo(before + 1);
    }

    @Test
    void statusCarriesErrorInfoAsTheSpecSays() throws Exception {
        StatusException status = GrpcErrorMapper.toStatus(
                new SpartaException(ErrorCode.USERNAME_TAKEN, "username", Map.of("suggestion", "anna2")));

        com.google.rpc.Status rpc = StatusProto.fromStatusAndTrailers(status.getStatus(), status.getTrailers());
        ErrorInfo info = rpc.getDetails(0).unpack(ErrorInfo.class);
        assertThat(rpc.getCode()).isEqualTo(Status.Code.ALREADY_EXISTS.value());
        assertThat(rpc.getMessage()).isEqualTo(ErrorCode.USERNAME_TAKEN.message());
        assertThat(info.getReason()).isEqualTo("USERNAME_TAKEN");
        assertThat(info.getDomain()).isEqualTo("sparta");
        assertThat(info.getMetadataMap()).containsEntry("field", "username")
                .containsEntry("details", "{\"suggestion\":\"anna2\"}");
    }

    @Test
    void nothingFromTheExceptionOrItsCauseIsSent() {
        var e = new SpartaException(ErrorCode.INTERNAL_ERROR, null, null,
                new IllegalStateException("select * from users"));
        StatusException status = GrpcErrorMapper.toStatus(e);

        assertThat(status.getStatus().getDescription()).isEqualTo(ErrorCode.INTERNAL_ERROR.message());
        assertThat(status.getStatus().getCause()).isNull();
        assertThat(status.getTrailers().toString()).doesNotContain("select").doesNotContain("IllegalState");
    }

    // ── AC-8 and AC-9: real calls ────────────────────────────────────────────

    @Test
    void clientGetsTheServersCodeBack() {                                                       // AC-8
        nextError = () -> new SpartaException(ErrorCode.NOT_FOUND);

        SpartaException e = callAndMap("x");

        assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(e.field()).isNull();
        assertThat(e.details()).isEmpty();
    }

    @Test
    void numbersInDetailsComeBackAsNumbers() {                                                  // AC-8
        nextError = () -> new SpartaException(ErrorCode.RESEND_TOO_SOON, null, Map.of("retryAfterSec", 42));

        SpartaException e = callAndMap("x");

        assertThat(e.code()).isEqualTo(ErrorCode.RESEND_TOO_SOON);
        assertThat(e.details().get("retryAfterSec")).isEqualTo(42).isNotEqualTo("42");
        assertThat(RestErrorMapper.toReply(e, "r").error().message())
                .isEqualTo("You can request a new code in 42 seconds.");
    }

    @Test
    void aTimeoutBecomesServiceUnavailable() {                                                  // AC-9
        StatusRuntimeException timeout = catchCall(() -> ClientCalls.blockingUnaryCall(
                channel, CALL, io.grpc.CallOptions.DEFAULT.withDeadlineAfter(100, TimeUnit.MILLISECONDS), "slow"));

        assertThat(timeout.getStatus().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
        assertThat(GrpcErrorMapper.toException(timeout).code()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE);
    }

    @Test
    void aPlainErrorWithoutErrorInfoBecomesInternalError() {
        nextError = () -> Status.INTERNAL.withDescription("NullPointerException at Foo.java:12").asRuntimeException();

        assertThat(callAndMap("x").code()).isEqualTo(ErrorCode.INTERNAL_ERROR);
    }

    // ── fallbacks ────────────────────────────────────────────────────────────

    @Test
    void statusesWithoutErrorInfo() {
        assertThat(map(Status.UNAVAILABLE)).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE);
        assertThat(map(Status.DEADLINE_EXCEEDED)).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE);
        assertThat(map(Status.NOT_FOUND)).isEqualTo(ErrorCode.INTERNAL_ERROR);
        assertThat(map(Status.UNKNOWN)).isEqualTo(ErrorCode.INTERNAL_ERROR);
        assertThat(map(Status.CANCELLED)).isEqualTo(ErrorCode.INTERNAL_ERROR);
    }

    @Test
    void aCodeThisServiceDoesNotKnowBecomesInternalError() {
        assertThat(mapInfo(Status.NOT_FOUND, info("NO_SUCH_CODE_YET", "sparta"))).isEqualTo(ErrorCode.INTERNAL_ERROR);
    }

    @Test
    void errorInfoFromAnotherDomainIsIgnored() {
        assertThat(mapInfo(Status.UNAVAILABLE, info("NOT_FOUND", "googleapis.com")))
                .isEqualTo(ErrorCode.SERVICE_UNAVAILABLE);
    }

    @Test
    void unreadableDetailsKeepTheCode() {
        ErrorInfo info = info("RESEND_TOO_SOON", "sparta").toBuilder().putMetadata("details", "{not json").build();
        SpartaException e = toException(Status.RESOURCE_EXHAUSTED, info);
        assertThat(e.code()).isEqualTo(ErrorCode.RESEND_TOO_SOON);
        assertThat(e.details()).isEmpty();
    }

    @Test
    void theOriginalCallErrorIsKeptAsTheCause() {
        StatusRuntimeException call = Status.UNAVAILABLE.asRuntimeException();
        assertThat(GrpcErrorMapper.toException(call)).hasCause(call);
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private static SpartaException callAndMap(String request) {
        return GrpcErrorMapper.toException(catchCall(
                () -> ClientCalls.blockingUnaryCall(channel, CALL, io.grpc.CallOptions.DEFAULT, request)));
    }

    private static StatusRuntimeException catchCall(Runnable call) {
        try {
            call.run();
        } catch (StatusRuntimeException e) {
            return e;
        }
        throw new AssertionError("the call should have failed");
    }

    private static ErrorCode map(Status status) {
        return GrpcErrorMapper.toException(status.asRuntimeException()).code();
    }

    private static ErrorInfo info(String reason, String domain) {
        return ErrorInfo.newBuilder().setReason(reason).setDomain(domain).build();
    }

    private static ErrorCode mapInfo(Status status, ErrorInfo info) {
        return toException(status, info).code();
    }

    private static SpartaException toException(Status status, ErrorInfo info) {
        var rpc = com.google.rpc.Status.newBuilder().setCode(status.getCode().value()).addDetails(Any.pack(info)).build();
        return GrpcErrorMapper.toException(StatusProto.toStatusRuntimeException(rpc));
    }

    private static double count(ErrorCode code) {
        var counter = REGISTRY.find("sparta.errors").tag("code", code.name()).tag("channel", "grpc").counter();
        return counter == null ? 0 : counter.count();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Plain text in and out, enough for a test method. */
    private static final class Text implements MethodDescriptor.Marshaller<String> {
        @Override
        public InputStream stream(String value) {
            return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public String parse(InputStream stream) {
            try {
                return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
