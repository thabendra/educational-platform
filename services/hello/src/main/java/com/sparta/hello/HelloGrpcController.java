package com.sparta.hello;

import com.sparta.contracts.hello.v1.HelloServiceGrpc;
import com.sparta.contracts.hello.v1.SayHelloRequest;
import com.sparta.contracts.hello.v1.SayHelloResponse;
import com.sparta.platform.grpc.client.GrpcClients;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * GET /hello/grpc (CON-02 done_when): hello calls its own HelloService/SayHello as one service calls another, through
 * GrpcClients (its policy: deadline 1 s, retry, breaker, bulkhead), the Kubernetes Service hello:9090 and the mesh.
 * A failed call answers with its SPARTA error (503 SERVICE_UNAVAILABLE, 400 FIELD_INVALID).
 */
@RestController
@RequestMapping("/hello")
public class HelloGrpcController {

    public record GrpcGreeting(String message, String servedBy) {
    }

    private static final Logger log = LoggerFactory.getLogger(HelloGrpcController.class);

    private final HelloServiceGrpc.HelloServiceBlockingStub hello;

    /** The client is made at start: without a policy for it, hello would not start (CON-02 AC-3). */
    public HelloGrpcController(GrpcClients clients) {
        this.hello = clients.get(HelloServiceGrpc.HelloServiceBlockingStub.class);
    }

    @GetMapping("/grpc")
    public GrpcGreeting sayHello(@RequestParam(defaultValue = "SPARTA") String name) {
        SayHelloResponse reply = GrpcClients.call(() -> hello.sayHello(SayHelloRequest.newBuilder().setName(name).build()));
        log.atInfo().addKeyValue("event", "hello.grpc_called").addKeyValue("servedBy", reply.getServedBy())
                .log("hello.grpc_called");
        return new GrpcGreeting(reply.getMessage(), reply.getServedBy());
    }
}
