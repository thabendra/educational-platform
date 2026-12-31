package com.sparta.video;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import com.sparta.contracts.account.v1.AccountSyncPage;
import com.sparta.contracts.account.v1.AccountSyncServiceGrpc;
import com.sparta.contracts.engagement.v1.SubscribedChannelsResponse;
import com.sparta.contracts.engagement.v1.SubscriptionLookupServiceGrpc;
import com.sparta.contracts.test.GrpcStub;
import com.sparta.platform.grpc.client.ClientPolicies;
import com.sparta.platform.grpc.client.GrpcClients;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * A stand-in Account for Video's Spring tests: the app's gRPC client, with caller video's real policy
 * (client-policies.yaml), on the stand-in's channel. {@link #ACCOUNT} answers the vendor resync with no accounts;
 * a test that needs other answers sets them on its own stub ({@link #answering}). Calls to engagement go to
 * {@link #ENGAGEMENT} (VID-14), which follows no channel unless a test says otherwise.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestAccount {

    public static final GrpcStub ACCOUNT = GrpcStub.of(AccountSyncServiceGrpc.class)
            .answer(AccountSyncServiceGrpc.getListAccountsForSyncMethod(),
                    request -> AccountSyncPage.getDefaultInstance());

    public static final GrpcStub ENGAGEMENT = GrpcStub.of(SubscriptionLookupServiceGrpc.class)
            .answer(SubscriptionLookupServiceGrpc.getGetSubscribedChannelsMethod(),
                    request -> SubscribedChannelsResponse.getDefaultInstance());

    @Bean(destroyMethod = "close")
    GrpcClients grpcClientsToTheStandIn(MeterRegistry meters) {
        return answering(ACCOUNT, meters);
    }

    /** The app's client on another stand-in's channel. */
    public static GrpcClients answering(GrpcStub account, MeterRegistry meters) {
        return new GrpcClients("video", ClientPolicies.load(),
                target -> "engagement".equals(target) ? ENGAGEMENT.channel() : account.channel(), meters);
    }
}
