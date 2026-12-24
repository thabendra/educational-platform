package com.sparta.platform.grpc.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.sparta.contracts.engagement.v1.AreFriendsRequest;
import com.sparta.contracts.engagement.v1.AreFriendsResponse;
import com.sparta.contracts.engagement.v1.FriendServiceGrpc;
import io.grpc.ConnectivityState;
import io.grpc.Grpc;
import io.grpc.InsecureServerCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;

/** GrpcClientsAutoConfiguration (CON-02): the bean every service with the library gets. */
class GrpcClientsAutoConfigurationTest {

    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(GrpcClientsAutoConfiguration.class));

    @Test
    void aServiceWithTheLibraryGetsItsClients() {
        context.withPropertyValues("spring.application.name=chat").run(app -> {
            assertThat(app).hasSingleBean(GrpcClients.class).hasSingleBean(ClusterChannels.class);
            assertThat(app.getBean(GrpcClients.class).get(FriendServiceGrpc.FriendServiceBlockingStub.class))
                    .isNotNull();
        });
    }

    @Test
    void theCallerIsOtelServiceNameBeforeTheApplicationName() {
        MockEnvironment both = new MockEnvironment().withProperty("OTEL_SERVICE_NAME", "chat")
                .withProperty("spring.application.name", "chat-local");

        assertThat(GrpcClientsAutoConfiguration.caller(both)).isEqualTo("chat");
        assertThat(GrpcClientsAutoConfiguration.caller(new MockEnvironment()
                .withProperty("spring.application.name", "video"))).isEqualTo("video");
    }

    @Test
    void withoutAServiceNameTheStartFails() {
        context.run(app -> assertThat(app).hasFailed().getFailure()
                .rootCause().hasMessageContaining("set OTEL_SERVICE_NAME"));
    }

    @Test
    void theSpartaGrpcSettingsTuneThePolicyDefaults() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("sparta.grpc.default-deadline-ms", "1500")
                .withProperty("sparta.grpc.breaker.open-sec", "60")
                .withProperty("sparta.grpc.other", "ignored");

        Map<String, String> settings = GrpcClientsAutoConfiguration.settings(environment);

        assertThat(settings).containsExactly(Map.entry("shared.grpc.default-deadline-ms", "1500"),
                Map.entry("shared.grpc.breaker.open-sec", "60"));
        assertThat(ClientPolicies.load(settings).defaults().deadline().toMillis()).isEqualTo(1500);
    }

    @Test
    void aBadSettingStopsTheStart() {
        context.withPropertyValues("spring.application.name=chat", "sparta.grpc.default-deadline-ms=fast")
                .run(app -> assertThat(app).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("shared.grpc.default-deadline-ms must be a whole number"));
    }

    @Test
    void aTargetIsItsKubernetesServiceUnlessAnAddressIsSet() {
        context.withPropertyValues("spring.application.name=chat", "sparta.grpc.targets.video=localhost:9195")
                .run(app -> {
                    ClusterChannels channels = app.getBean(ClusterChannels.class);
                    assertThat(channels.address("engagement")).isEqualTo("engagement.sparta.svc.cluster.local:9090");
                    assertThat(channels.address("video")).isEqualTo("localhost:9195");
                });
        context.withPropertyValues("spring.application.name=chat", "sparta.service.grpc-port=9191")
                .run(app -> assertThat(app.getBean(ClusterChannels.class).address("engagement"))
                        .isEqualTo("engagement.sparta.svc.cluster.local:9191"));
    }

    @Test
    void aCallReachesTheTargetsAddressOverTheNetworkAndClosingTheServiceClosesTheChannel() throws IOException {
        Server engagement = Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create())
                .addService(new FriendServiceGrpc.FriendServiceImplBase() {
                    @Override
                    public void areFriends(AreFriendsRequest request, StreamObserver<AreFriendsResponse> reply) {
                        reply.onNext(AreFriendsResponse.newBuilder().setFriends(true).build());
                        reply.onCompleted();
                    }
                })
                .build().start();
        ManagedChannel[] channel = new ManagedChannel[1];
        try {
            context.withPropertyValues("spring.application.name=chat",
                    "sparta.grpc.targets.engagement=localhost:" + engagement.getPort()).run(app -> {
                        var friends = app.getBean(GrpcClients.class).get(FriendServiceGrpc.FriendServiceBlockingStub.class);
                        // get() started the connection; a cold JVM's first one can take longer than the 1 s deadline
                        awaitReady(app.getBean(ClusterChannels.class).apply("engagement"));
                        assertThat(friends.areFriends(AreFriendsRequest.newBuilder().setUserA("a").setUserB("b").build())
                                .getFriends()).isTrue();
                        channel[0] = app.getBean(ClusterChannels.class).apply("engagement");
                        assertThat(channel[0].isShutdown()).isFalse();
                    });
            assertThat(channel[0].isShutdown()).isTrue();   // the context closed it
        } finally {
            engagement.shutdownNow();
            try {
                engagement.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    void aClientStartsConnectingWhenItIsMade() throws IOException {
        Server engagement = Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create())
                .addService(new FriendServiceGrpc.FriendServiceImplBase() { })
                .build().start();
        try {
            context.withPropertyValues("spring.application.name=chat",
                    "sparta.grpc.targets.engagement=localhost:" + engagement.getPort()).run(app -> {
                        app.getBean(GrpcClients.class).get(FriendServiceGrpc.FriendServiceBlockingStub.class);
                        ManagedChannel channel = app.getBean(ClusterChannels.class).apply("engagement");
                        assertThat(channel.getState(false)).isNotEqualTo(ConnectivityState.IDLE);   // no call yet
                        awaitReady(channel);
                    });
        } finally {
            engagement.shutdownNow();
        }
    }

    private static void awaitReady(ManagedChannel channel) {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (channel.getState(true) != ConnectivityState.READY) {
            if (System.nanoTime() > until) {
                throw new AssertionError("channel not ready after 10 s: " + channel.getState(false));
            }
            Thread.onSpinWait();
        }
    }

    @Test
    void aServiceThatNeverAsksForAClientOpensNoChannel() {
        context.withPropertyValues("spring.application.name=chat", "sparta.grpc.targets.engagement=localhost:1")
                .run(app -> assertThat(app).hasNotFailed());   // nothing connects until get()
    }
}
