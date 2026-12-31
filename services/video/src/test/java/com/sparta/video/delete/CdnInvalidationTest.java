package com.sparta.video.delete;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.CreateInvalidationRequest;
import software.amazon.awssdk.services.cloudfront.model.CreateInvalidationResponse;

/** The CloudFront invalidation of a deleted video (VID-16, D172 a), with a stand-in CloudFront client. */
class CdnInvalidationTest {

    final List<CreateInvalidationRequest> asked = new ArrayList<>();

    /** A CloudFront client that keeps each CreateInvalidation, or fails it. */
    CloudFrontClient cloudFront(boolean fails) {
        InvocationHandler handler = (proxy, method, args) -> {
            if (method.getName().equals("createInvalidation") && args[0] instanceof CreateInvalidationRequest) {
                if (fails) {
                    throw SdkClientException.create("down");
                }
                asked.add((CreateInvalidationRequest) args[0]);
                return CreateInvalidationResponse.builder().build();
            }
            if (method.isDefault()) {   // the builder form builds the request and calls the one above
                return InvocationHandler.invokeDefault(proxy, method, args);
            }
            return null;   // close
        };
        return (CloudFrontClient) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {CloudFrontClient.class}, handler);
    }

    @Test
    void noDistribution_noCall() {
        try (CdnInvalidation cdn = new CdnInvalidation(new CdnInvalidation.Cdn("  "))) {
            assertThat(cdn.invalidate(UUID.randomUUID())).isTrue();
        }
        assertThat(new CdnInvalidation.Cdn(null).mediaDistributionId()).isNull();
        assertThat(new CdnInvalidation.Cdn(" E2ABC ").mediaDistributionId()).isEqualTo("E2ABC");
    }

    @Test
    void theVideosTwoPaths_withTheVideoAsTheReference() {
        UUID video = UUID.randomUUID();
        CdnInvalidation cdn = new CdnInvalidation("E2ABC", cloudFront(false));
        assertThat(cdn.invalidate(video)).isTrue();
        assertThat(cdn.invalidate(video)).isTrue();

        CreateInvalidationRequest request = asked.getFirst();
        assertThat(request.distributionId()).isEqualTo("E2ABC");
        assertThat(request.invalidationBatch().paths().quantity()).isEqualTo(2);
        assertThat(request.invalidationBatch().paths().items())
                .containsExactly("/streams/" + video + "/*", "/thumbnails/" + video + "/*");
        assertThat(asked.get(1).invalidationBatch().callerReference()).as("a try again asks for the same one")
                .isEqualTo(request.invalidationBatch().callerReference()).isEqualTo("video-delete-" + video);
    }

    @Test
    void cloudFrontDown_isAFailedStep() {
        assertThat(new CdnInvalidation("E2ABC", cloudFront(true)).invalidate(UUID.randomUUID())).isFalse();
    }
}
