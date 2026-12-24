package com.sparta.platform.listener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;

import com.sparta.contracts.events.AccountCreated;
import com.sparta.contracts.events.AccountRenamed;
import com.sparta.contracts.events.Channels;
import com.sparta.contracts.events.Envelope;
import com.sparta.contracts.events.EventTypes;
import com.sparta.contracts.events.ProcessingResult;
import com.sparta.contracts.events.VideoDeleted;
import com.sparta.contracts.events.VideoPublished;

import tools.jackson.databind.JsonNode;

/** Handler lookup by (queue, type) and the start-up checks of handler methods (PLT-05 unit tests, CON-01). */
class ListenerRegistryTest {

    static class Notices {
        @SpartaListener(queue = Channels.NOTIFICATION_VIDEO_EVENTS, type = EventTypes.Names.VIDEO_PUBLISHED)
        void onPublished(Envelope<VideoPublished> event) {
        }

        @SpartaListener(queue = Channels.NOTIFICATION_VIDEO_EVENTS, type = EventTypes.Names.VIDEO_DELETED)
        void onDeleted(Envelope<VideoDeleted> event) {
        }

        @SpartaListener(queue = Channels.RESULTS, type = EventTypes.Names.PROCESSING_RESULT, dedupe = false)
        void onResult(ProcessingResult result) {
        }

        void notAHandler(Envelope<VideoPublished> event) {
        }
    }

    @Test
    void handlersAreFoundByQueueAndType() {
        var registry = new ListenerRegistry();
        registry.register(new Notices());

        var published = registry.find("sparta-notification--video-events", "video.published");
        assertThat(published.method().getName()).isEqualTo("onPublished");
        assertThat(published.withEnvelope()).isTrue();
        assertThat(published.payloadType()).isEqualTo(VideoPublished.class);     // the type inside the Envelope
        assertThat(published.dedupe()).isTrue();

        var result = registry.find("sparta-results", "processing.result");
        assertThat(result.withEnvelope()).isFalse();
        assertThat(result.payloadType()).isEqualTo(ProcessingResult.class);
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
        assertThat(registry.find("sparta-results", "processing.result")).isNotNull();
    }

    @Test
    void aBeanWithoutHandlersAddsNothing() {
        var registry = new ListenerRegistry();
        registry.register("just a string bean");
        assertThat(registry.all()).isEmpty();
    }

    /** A type this library's tests make up (not in events.yaml): any payload class is accepted. */
    record Ping(int n) {
    }

    static class TestTypes {
        @SpartaListener(queue = "sparta-test--events", type = "test.ping")
        void onPing(Envelope<Ping> event) {
        }

        @SpartaListener(queue = "sparta-test-jobs", type = "test.job")
        void onJob(JsonNode job) {
        }
    }

    @Test
    void aMadeUpTypeMayTakeAnyClass() {
        var registry = new ListenerRegistry();
        registry.register(new TestTypes());
        assertThat(registry.find("sparta-test--events", "test.ping").payloadType()).isEqualTo(Ping.class);
        assertThat(registry.find("sparta-test-jobs", "test.job").payloadType()).isEqualTo(JsonNode.class);
    }

    static class NoArguments {
        @SpartaListener(queue = "sparta-test--events", type = "test.ping")
        void handle() {
        }
    }

    static class TwoArguments {
        @SpartaListener(queue = "sparta-test--events", type = "test.ping")
        void handle(Envelope<Ping> event, Ping payload) {
        }
    }

    static class ThreeArguments {
        @SpartaListener(queue = "sparta-test--events", type = "test.ping")
        void handle(Envelope<Ping> event, Ping payload, String extra) {
        }
    }

    @Test
    void aWrongMethodShapeStopsStartUpNamingTheMethod() {
        for (Object bean : new Object[] {new NoArguments(), new TwoArguments(), new ThreeArguments()}) {
            assertThatThrownBy(() -> new ListenerRegistry().register(bean))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(bean.getClass().getName() + ".handle")
                    .hasMessageContaining("(Envelope<payload record>)");
        }
    }

    static class BareEnvelope {
        @SuppressWarnings("rawtypes")
        @SpartaListener(queue = "sparta-test--events", type = "test.ping")
        void handle(Envelope event) {
        }
    }

    static class WildcardEnvelope {
        @SpartaListener(queue = "sparta-test--events", type = "test.ping")
        void handle(Envelope<?> event) {
        }
    }

    @Test
    void anEnvelopeMustNameItsPayload() {
        for (Object bean : new Object[] {new BareEnvelope(), new WildcardEnvelope()}) {
            assertThatThrownBy(() -> new ListenerRegistry().register(bean))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(bean.getClass().getName() + ".handle")
                    .hasMessageContaining("must name its payload: Envelope<VideoPublished>");
        }
    }

    // ── The payload of a type of events.yaml (CON-01) ──────────────────────────────────────────────

    static class WrongRecord {
        @SpartaListener(queue = Channels.NOTIFICATION_VIDEO_EVENTS, type = EventTypes.Names.VIDEO_PUBLISHED)
        void onPublished(Envelope<AccountCreated> event) {
        }
    }

    static class RawJson {
        @SpartaListener(queue = Channels.NOTIFICATION_VIDEO_EVENTS, type = EventTypes.Names.VIDEO_PUBLISHED)
        void onPublished(Envelope<JsonNode> event) {
        }
    }

    @Test
    void aRealTypeMustTakeItsOwnRecord() {
        assertThatThrownBy(() -> new ListenerRegistry().register(new WrongRecord()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("WrongRecord.onPublished")
                .hasMessageContaining("video.published carries com.sparta.contracts.events.VideoPublished, "
                        + "not com.sparta.contracts.events.AccountCreated");
        assertThatThrownBy(() -> new ListenerRegistry().register(new RawJson()))
                .hasMessageContaining("not tools.jackson.databind.JsonNode");
    }

    static class EventWithoutEnvelope {
        @SpartaListener(queue = Channels.NOTIFICATION_VIDEO_EVENTS, type = EventTypes.Names.VIDEO_PUBLISHED)
        void onPublished(VideoPublished payload) {
        }
    }

    static class ResultInAnEnvelope {
        @SpartaListener(queue = Channels.RESULTS, type = EventTypes.Names.PROCESSING_RESULT)
        void onResult(Envelope<ProcessingResult> result) {
        }
    }

    @Test
    void anEventComesInItsEnvelopeAndAWorkMessageWithoutOne() {
        assertThatThrownBy(() -> new ListenerRegistry().register(new EventWithoutEnvelope()))
                .hasMessageContaining("video.published is an event: take (Envelope<VideoPublished>)");
        assertThatThrownBy(() -> new ListenerRegistry().register(new ResultInAnEnvelope()))
                .hasMessageContaining("processing.result is a work-queue message without an Envelope: "
                        + "take (ProcessingResult)");
    }

    static class SecondNotices {
        @SpartaListener(queue = Channels.NOTIFICATION_VIDEO_EVENTS, type = EventTypes.Names.VIDEO_PUBLISHED)
        void alsoOnPublished(Envelope<VideoPublished> event) {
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

    // ── Checked against events.yaml (AC-11) ────────────────────────────────────────────────────────

    static class ChatHandlers {
        @SpartaListener(queue = Channels.CHAT_VIDEO_EVENTS, type = EventTypes.Names.VIDEO_PUBLISHED)
        void onPublished(Envelope<VideoPublished> event) {
        }

        @SpartaListener(queue = Channels.CHAT_ACCOUNT_EVENTS, type = EventTypes.Names.ACCOUNT_RENAMED)
        void onRenamed(Envelope<AccountRenamed> event) {
        }
    }

    /** Typos are only possible with hand-typed strings; the generated constants rule them out. */
    static class QueueTypo {
        @SpartaListener(queue = "sparta-chat--video-event", type = "video.published")
        void onPublished(Envelope<VideoPublished> event) {
        }
    }

    static class TypeTypo {
        @SpartaListener(queue = "sparta-chat--video-events", type = "video.publised")
        void onPublished(Envelope<VideoPublished> event) {
        }
    }

    private static ListenerRegistry checked(String service) {
        return new ListenerRegistry(QueueContract.load(), service);
    }

    @Test
    void realQueuesAndTypesOfThisServicePass() {
        var registry = checked("chat");
        registry.register(new ChatHandlers());
        assertThat(registry.all()).hasSize(2);
    }

    @Test
    void anUnknownQueueStopsStartUpNamingItAndTheMethod() {
        assertThatThrownBy(() -> checked("chat").register(new QueueTypo()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("unknown queue sparta-chat--video-event")
                .hasMessageContaining("QueueTypo.onPublished");
    }

    @Test
    void aTypeTheQueueDoesNotCarryStopsStartUp() {
        assertThatThrownBy(() -> checked("chat").register(new TypeTypo()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("has no message type video.publised")
                .hasMessageContaining("video.published");                  // the types it does carry
    }

    @Test
    void anotherServicesQueueStopsStartUp() {
        assertThatThrownBy(() -> checked("notification").register(new ChatHandlers()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is chat's queue, not notification's");
        assertThatThrownBy(() -> checked(null).register(new ChatHandlers()))
                .hasMessageContaining("spring.application.name is missing");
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
