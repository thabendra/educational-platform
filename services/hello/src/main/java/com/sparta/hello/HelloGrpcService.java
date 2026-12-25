package com.sparta.hello;

import com.sparta.contracts.hello.v1.HelloServiceGrpc;
import com.sparta.contracts.hello.v1.SayHelloRequest;
import com.sparta.contracts.hello.v1.SayHelloResponse;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.grpc.CallerContext;

import io.grpc.stub.StreamObserver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

/**
 * hello's gRPC method (CON-02 done_when): HelloService/SayHello of contracts/proto/sparta/hello/v1/hello.proto,
 * served on the gRPC port like every service's methods (Spring gRPC registers it; the starter adds the request id,
 * the caller and the error mapping). hello's own GET /hello/grpc calls it through GrpcClients and the mesh.
 */
@Service
public class HelloGrpcService extends HelloServiceGrpc.HelloServiceImplBase {

    static final int MAX_NAME = 50;
    private static final Logger log = LoggerFactory.getLogger(HelloGrpcService.class);

    private final String servedBy;

    public HelloGrpcService(Environment environment) {
        this.servedBy = environment.getProperty("HOSTNAME", "hello");   // Kubernetes sets it to the pod's name
    }

    @Override
    public void sayHello(SayHelloRequest request, StreamObserver<SayHelloResponse> reply) {
        String name = request.getName().strip();
        if (name.isEmpty() || name.length() > MAX_NAME) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "name");
        }
        // The request id is in the log context (the starter's interceptor): the caller's, through the mesh.
        log.atInfo().addKeyValue("event", "hello.grpc_served")
                .addKeyValue("callerHasUser", CallerContext.current().hasUser())
                .log("hello.grpc_served");
        reply.onNext(SayHelloResponse.newBuilder().setMessage("Hello, " + name).setServedBy(servedBy).build());
        reply.onCompleted();
    }
}
