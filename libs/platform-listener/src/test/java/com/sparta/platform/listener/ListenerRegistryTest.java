package com.sparta.platform.listener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;

import tools.jackson.databind.JsonNode;

/** Handler lookup by (queue, type) and the start-up checks of handler methods (PLT-05 unit tests). */
class ListenerRegistryTest {

    record VideoPublished(String videoId) {
    }

    static class Notices {
        @SpartaListener(queue = "sparta-notification--video-events", type = "video.published")
        void onPublished(Envelope envelope, VideoPublished payload) {
        }

        @SpartaListener(queue = "sparta-notification--video-events", type = "video.deleted")
        void onDeleted(Envelope envelope, JsonNode payload) {
        }

        @SpartaListener(queue = "sparta-results", type = "video.processed", dedupe = false)
        void onResult(JsonNode result) {
        }

        void notAHandler(Envelope envelope, VideoPublished payload) {
        }
    }

    @Test
    void handlersAreFoundByQueueAndType() {
        var registry = new ListenerRegistry();
        registry.register(new Notices());

        var published = registry.find("sparta-notification--video-events", "video.published");
        assertThat(published.method().getName()).isEqualTo("onPublished");
        assertThat(published.withEnvelope()).isTrue();
        assertThat(published.payloadType()).isEqualTo(VideoPublished.class);
        assertThat(published.dedupe()).isTrue();

        var result = registry.find("sparta-results", "video.processed");
        assertThat(result.withEnvelope()).isFalse();
        assertThat(result.dedupe()).isFalse();

        assertThat(registry.all()).hasSize(3);
    }

    @Test
    void anUnknownQueueOrTypeHasNoHandler() {
        var registry = new ListenerRegistry();
        registry.register(new Notices());
        assertThat(registry.find("sparta-notification--video-events", "video.renamed")).isNull();
        assertThat(registry.find("sparta-chat--video-events", "video.published")).isNull();
    }

    @Test
    void aProxiedBeanIsCalledThroughItsProxy() {
        var proxy = new ProxyFactory(new Notices());
        proxy.setProxyTargetClass(true);
        var registry = new ListenerRegistry();
        registry.register(proxy.getProxy());
        assertThat(registry.find("sparta-results", "video.processed")).isNotNull();
    }

    @Test
    void aBeanWithoutHandlersAddsNothing() {
        var registry = new ListenerRegistry();
        registry.register("just a string bean");
        assertThat(registry.all()).isEmpty();
    }

    static class NoArguments {
        @SpartaListener(queue = "sparta-test--events", type = "test.ping")
        void handle() {
        }
    }

    static class EnvelopeSecond {
        @SpartaListener(queue = "sparta-test--events", type = "test.ping")
        void handle(JsonNode payload, Envelope envelope) {
        }
    }

    static class OnlyEnvelope {
        @SpartaListener(queue = "sparta-test--events", type = "test.ping")
        void handle(Envelope envelope) {
        }
    }

    static class ThreeArguments {
        @SpartaListener(queue = "sparta-test--events", type = "test.ping")
        void handle(Envelope envelope, JsonNode payload, String extra) {
        }
    }

    @Test
    void aWrongMethodShapeStopsStartUpNamingTheMethod() {
        for (Object bean : new Object[] {new NoArguments(), new EnvelopeSecond(), new OnlyEnvelope(),
                new ThreeArguments()}) {
            assertThatThrownBy(() -> new ListenerRegistry().register(bean))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(bean.getClass().getName() + ".handle")
                    .hasMessageContaining("(Envelope, payload)");
        }
    }

    static class SecondNotices {
        @SpartaListener(queue = "sparta-notification--video-events", type = "video.published")
        void alsoOnPublished(Envelope envelope, JsonNode payload) {
        }
    }

    @Test
    void twoHandlersForOneQueueAndTypeStopStartUp() {
        var registry = new ListenerRegistry();
        registry.register(new Notices());
        assertThatThrownBy(() -> registry.register(new SecondNotices()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("two @SpartaListener handlers")
                .hasMessageContaining("onPublished").hasMessageContaining("alsoOnPublished");
    }

    static class BlankQueue {
        @SpartaListener(queue = " ", type = "test.ping")
        void handle(JsonNode message) {
        }
    }

    static class LongType {
        @SpartaListener(queue = "sparta-test--events",
                type = "a-type-name-that-is-much-longer-than-the-sixty-four-characters-the-table-keeps")
        void handle(JsonNode message) {
        }
    }

    @Test
    void aBlankQueueOrAnOverlongTypeIsRefused() {
        assertThatThrownBy(() -> new ListenerRegistry().register(new BlankQueue()))
                .hasMessageContaining("queue must be");
        assertThatThrownBy(() -> new ListenerRegistry().register(new LongType()))
                .hasMessageContaining("type must be");
    }
}
