package com.sparta.platform.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.TimeUnit;

import com.sparta.platform.TestApplication;
import com.sparta.platform.core.grpc.CallerContext;

import io.grpc.BindableService;
import io.grpc.CallOptions;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.ServerCalls;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;

/**
 * The server side of CallerContext (CON-02 AC-7): a service of the starter sees who the call is for, and its logs
 * carry the request id the caller sent.
 */
@SpringBootTest(classes = {TestApplication.class, GrpcCallerContextTest.Service.class}, properties = {
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + GrpcCallerContextTest.SERVER,
})
@ExtendWith(OutputCaptureExtension.class)
class GrpcCallerContextTest {

    static final String SERVER = "sparta-grpc-caller-test";
    private static final String ALICE = "0190f5c2-1d2e-7a3b-8c4d-5e6f7a8b9c0d";
    private static final String R1 = "0190f5c2-0000-7000-8000-0000000000a1";
    private static final Logger log = LoggerFactory.getLogger(GrpcCallerContextTest.class);

    static final MethodDescriptor<String, String> WHO = MethodDescriptor.<String, String>newBuilder()
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName("test.Caller/Who")
            .setRequestMarshaller(new SpartaGrpcExceptionHandlerTest.Text())
            .setResponseMarshaller(new SpartaGrpcExceptionHandlerTest.Text())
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
    void theServerSeesTheUserRoleAndRequestIdAndLogsTheRequestId(CapturedOutput output) {   // AC-7
        Metadata headers = new Metadata();
        headers.put(CallerContext.USER_ID, ALICE);
        headers.put(CallerContext.USER_ROLE, "VENDOR");
        headers.put(CallerContext.REQUEST_ID, R1);

        assertThat(who(headers)).isEqualTo(ALICE + " VENDOR " + R1);
        assertThat(output.getOut().lines().filter(l -> l.contains("\"caller.seen\"")).findFirst())
                .hasValueSatisfying(line -> assertThat(line).contains("\"request_id\":\"" + R1 + "\""));
    }

    @Test
    void aCallForNoUserHasNoneAndGetsTheServersOwnRequestId() {
        String[] seen = who(new Metadata()).split(" ");

        assertThat(seen[0]).isEqualTo("null");
        assertThat(seen[1]).isEqualTo("null");
        assertThat(seen[2]).matches("[0-9a-f-]{36}");   // made by the server (PLT-01)
    }

    @Test
    void badlyFormedHeadersAreDropped() {
        Metadata headers = new Metadata();
        headers.put(CallerContext.USER_ID, "alice");
        headers.put(CallerContext.USER_ROLE, "VENDOR");

        assertThat(who(headers)).startsWith("null null ");
    }

    @Test
    void theFirstErrorIsPreparedAtStart(@Autowired ApplicationContext app) {   // CON-02: no cold 1.6 s first error
        assertThat(app.getBean("spartaGrpcErrorWarmUp")).isInstanceOf(SmartInitializingSingleton.class);
    }

    private String who(Metadata headers) {
        return ClientCalls.blockingUnaryCall(
                ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(headers)),
                WHO, CallOptions.DEFAULT, "who");
    }

    /** Answers who the call is for, and logs a line while serving it. */
    @TestConfiguration
    static class Service {

        @Bean
        BindableService callerService() {
            return () -> ServerServiceDefinition.builder("test.Caller")
                    .addMethod(WHO, ServerCalls.asyncUnaryCall((request, reply) -> {
                        CallerContext caller = CallerContext.current();
                        log.atInfo().addKeyValue("event", "caller.seen").log("caller.seen");
                        reply.onNext(caller.userId() + " " + caller.role() + " " + caller.requestId());
                        reply.onCompleted();
                    }))
                    .build();
        }
    }
}
