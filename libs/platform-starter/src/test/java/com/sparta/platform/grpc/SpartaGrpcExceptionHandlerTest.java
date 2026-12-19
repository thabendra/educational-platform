package com.sparta.platform.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLTransientConnectionException;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import jakarta.persistence.OptimisticLockException;

import com.sparta.platform.TestApplication;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.GrpcErrorMapper;
import com.sparta.platform.core.error.SpartaException;

import io.grpc.BindableService;
import io.grpc.CallOptions;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.ServerCalls;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * The starter's gRPC server sends every exception through GrpcErrorMapper (PLT-03). A test service
 * (defined by hand, no .proto) throws what its request names; the client maps the reply back.
 */
@SpringBootTest(classes = {TestApplication.class, SpartaGrpcExceptionHandlerTest.Service.class}, properties = {
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + SpartaGrpcExceptionHandlerTest.SERVER,
})
@ExtendWith(OutputCaptureExtension.class)
class SpartaGrpcExceptionHandlerTest {

    static final String SERVER = "sparta-grpc-error-test";
    private static final String ID = "0190f5c2-1d2e-7a3b-8c4d-5e6f7a8b9c0d";

    static final MethodDescriptor<String, String> CALL = MethodDescriptor.<String, String>newBuilder()
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName("test.Errors/Call")
            .setRequestMarshaller(new Text())
            .setResponseMarshaller(new Text())
            .build();

    private ManagedChannel channel;

    @BeforeEach
    void connect() {
        channel = InProcessChannelBuilder.forName(SERVER).build();
    }

    @AfterEach
    void disconnect() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    void businessErrorComesBackWithCodeFieldAndDetails(CapturedOutput output) {                // AC-8
        StatusRuntimeException e = call("taken");

        assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.ALREADY_EXISTS);
        SpartaException back = GrpcErrorMapper.toException(e);
        assertThat(back.code()).isEqualTo(ErrorCode.USERNAME_TAKEN);
        assertThat(back.field()).isEqualTo("username");
        assertThat(back.details()).containsEntry("retryAfterSec", 42);
        assertThat(lineWith(output, "\"event\":\"request.rejected\"")).contains("\"level\":\"INFO\"")
                .contains("\"errorCode\":\"USERNAME_TAKEN\"").contains("\"request_id\":\"" + ID + "\"");
    }

    @Test
    void notFoundComesBackAsNotFound() {                                                       // AC-8
        assertThat(GrpcErrorMapper.toException(call("not-found")).code()).isEqualTo(ErrorCode.NOT_FOUND);
    }

    @Test
    void aBugIsInternalErrorWithNothingInsideLeaking(CapturedOutput output) {
        StatusRuntimeException e = call("bug");

        assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
        assertThat(e.getStatus().getDescription()).isEqualTo(ErrorCode.INTERNAL_ERROR.message());
        assert e.getTrailers() != null;
        assertThat(e.getTrailers().toString()).doesNotContain("secret internal detail");
        assertThat(GrpcErrorMapper.toException(e).code()).isEqualTo(ErrorCode.INTERNAL_ERROR);
        assertThat(lineWith(output, "\"event\":\"request.failed\"")).contains("\"level\":\"ERROR\"")
                .contains("secret internal detail");
    }

    @Test
    void aLostVersionCheckIsEditConflict() {
        assertThat(GrpcErrorMapper.toException(call("conflict")).code()).isEqualTo(ErrorCode.EDIT_CONFLICT);
    }

    @Test
    void aDownDatabaseIsServiceUnavailable() {
        assertThat(GrpcErrorMapper.toException(call("db-down")).code()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE);
    }

    @Test
    void anUnhandledConstraintIsInternalError() {
        StatusRuntimeException e = call("unique");
        assertThat(GrpcErrorMapper.toException(e).code()).isEqualTo(ErrorCode.INTERNAL_ERROR);
        assert e.getTrailers() != null;
        assertThat(e.getTrailers().toString()).doesNotContain("users_email_uk");
    }

    @Test
    void aFailedCallToAnotherServiceIsPassedOnWithItsCode() {
        assertThat(GrpcErrorMapper.toException(call("downstream")).code()).isEqualTo(ErrorCode.CODE_EXPIRED);
    }

    private StatusRuntimeException call(String request) {
        Metadata headers = new Metadata();
        headers.put(GrpcRequestIdInterceptor.KEY, ID);
        try {
            ClientCalls.blockingUnaryCall(
                    ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(headers)),
                    CALL, CallOptions.DEFAULT, request);
        } catch (StatusRuntimeException e) {
            return e;
        }
        throw new AssertionError("the call should have failed");
    }

    private static String lineWith(CapturedOutput output, String text) {
        return output.getOut().lines().filter(l -> l.contains(text)).findFirst()
                .orElseThrow(() -> new AssertionError("No log line with " + text + " in:\n" + output.getOut()));
    }

    /** A gRPC service that throws whatever its request names. */
    @TestConfiguration
    static class Service {

        @Bean
        BindableService errorsService() {
            return () -> ServerServiceDefinition.builder("test.Errors")
                    .addMethod(CALL, ServerCalls.asyncUnaryCall((request, reply) -> {
                        throw switch (request) {
                            case "taken" -> new SpartaException(ErrorCode.USERNAME_TAKEN, "username",
                                    Map.of("retryAfterSec", 42));
                            case "not-found" -> new SpartaException(ErrorCode.NOT_FOUND);
                            case "conflict" -> new OptimisticLockException("row changed");
                            case "db-down" -> new RuntimeException("query failed",
                                    new SQLTransientConnectionException("Connection is not available"));
                            case "unique" -> new DataIntegrityViolationException(
                                    "duplicate key value violates unique constraint \"users_email_uk\"");
                            case "downstream" -> {
                                // What a client stub throws when the service it called replied CODE_EXPIRED.
                                var sent = GrpcErrorMapper.toStatus(new SpartaException(ErrorCode.CODE_EXPIRED));
                                yield new StatusRuntimeException(sent.getStatus(), sent.getTrailers());
                            }
                            default -> new IllegalStateException("secret internal detail");
                        };
                    }))
                    .build();
        }
    }

    /** Plain text in and out, enough for a test method. */
    static final class Text implements MethodDescriptor.Marshaller<String> {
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
