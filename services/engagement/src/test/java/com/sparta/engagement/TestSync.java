package com.sparta.engagement;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import com.sparta.contracts.account.v1.AccountSyncPage;
import com.sparta.contracts.account.v1.AccountSyncServiceGrpc;
import com.sparta.contracts.test.GrpcStub;
import com.sparta.contracts.video.v1.VideoSyncPage;
import com.sparta.contracts.video.v1.VideoSyncServiceGrpc;
import com.sparta.platform.grpc.client.ClientPolicies;
import com.sparta.platform.grpc.client.GrpcClients;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * A stand-in Account and Video for Engagement's Spring tests: the app's gRPC client, with caller engagement's real
 * policies (client-policies.yaml), on the stand-ins' channels. Both answer the resyncs with nothing; a test that needs
 * other answers passes its own stubs ({@link #answering}).
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestSync {

    public static final GrpcStub ACCOUNT = GrpcStub.of(AccountSyncServiceGrpc.class)
            .answer(AccountSyncServiceGrpc.getListAccountsForSyncMethod(),
                    request -> AccountSyncPage.getDefaultInstance());

    public static final GrpcStub VIDEO = GrpcStub.of(VideoSyncServiceGrpc.class)
            .answer(VideoSyncServiceGrpc.getListVideosForSyncMethod(), request -> VideoSyncPage.getDefaultInstance());

    @Bean(destroyMethod = "close")
    GrpcClients grpcClientsToTheStandIns(MeterRegistry meters) {
        return answering(ACCOUNT, VIDEO, meters);
    }

    /** The app's client on other stand-ins' channels. */
    public static GrpcClients answering(GrpcStub account, GrpcStub video, MeterRegistry meters) {
        return new GrpcClients("engagement", ClientPolicies.load(),
                target -> "video".equals(target) ? video.channel() : account.channel(), meters);
    }
}
