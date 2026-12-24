package com.sparta.platform.listener;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.sparta.contracts.events.AccountRenamed;
import com.sparta.contracts.events.Channels;
import com.sparta.contracts.events.Envelope;
import com.sparta.contracts.events.EventTypes;
import com.sparta.contracts.events.VideoDeleted;
import com.sparta.contracts.events.VideoPublished;

/**
 * When the listener base switches itself on (PLT-05). No database or SQS call succeeds here (both are unreachable):
 * the beans are made and the pollers started and stopped.
 */
class ListenerAutoConfigurationTest {

    private static final String[] SETTINGS = {
            "spring.application.name=chat", "sparta.processed-events.retention-days=15",
            "sparta.observability.trace-link-after-sec=300",
            "sparta.listener.wait-time-sec=1", "sparta.listener.batch-size=10", "sparta.listener.concurrency=5",
            "sparta.listener.handler-timeout-sec=45", "sparta.listener.stop-timeout-sec=1",
            "sparta.listener.pause-on-failure-sec=10",
            "spring.datasource.url=jdbc:postgresql://localhost:1/none",
            "spring.datasource.hikari.connection-timeout=250",
            "spring.cloud.aws.region.static=eu-west-1", "spring.cloud.aws.endpoint=http://localhost:1",
            "spring.cloud.aws.credentials.access-key=test", "spring.cloud.aws.credentials.secret-key=test"};

    private static final Class<?>[] SERVICE = {
            org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration.class,
            org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration.class,
            org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration.class,
            org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration.class,
            com.sparta.platform.json.SpartaJsonConfiguration.class,
            io.awspring.cloud.autoconfigure.core.AwsAutoConfiguration.class,
            io.awspring.cloud.autoconfigure.core.CredentialsProviderAutoConfiguration.class,
            io.awspring.cloud.autoconfigure.core.RegionProviderAutoConfiguration.class,
            io.awspring.cloud.autoconfigure.sqs.SqsAutoConfiguration.class,
            ListenerAutoConfiguration.class};

    /** A feature with handlers on two queues. */
    @Configuration(proxyBeanMethods = false)
    static class Feature {
        @Bean
        Handlers handlers() {
            return new Handlers();
        }
    }

    static class Handlers {
        @SpartaListener(queue = Channels.CHAT_VIDEO_EVENTS, type = EventTypes.Names.VIDEO_PUBLISHED)
        void onPublished(Envelope<VideoPublished> event) {
        }

        @SpartaListener(queue = Channels.CHAT_VIDEO_EVENTS, type = EventTypes.Names.VIDEO_DELETED)
        void onDeleted(Envelope<VideoDeleted> event) {
        }

        @SpartaListener(queue = Channels.CHAT_ACCOUNT_EVENTS, type = EventTypes.Names.ACCOUNT_RENAMED)
        void onRenamed(Envelope<AccountRenamed> event) {
        }
    }

    private ApplicationContextRunner service() {
        return new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(SERVICE))
                .withUserConfiguration(Feature.class).withPropertyValues(SETTINGS);
    }

    @Test
    void aServiceGetsOnePollerPerQueueWithTheContractsSettings() {
        service().withPropertyValues("sparta.aws.account-id=000000000000").run(context -> {
            assertThat(context).hasNotFailed();
            var containers = context.getBean(ListenerContainers.class);
            assertThat(containers.isRunning()).isTrue();
            assertThat(containers.pollers()).extracting(QueuePoller::queue)
                    .containsExactly("sparta-chat--account-events", "sparta-chat--video-events");
            assertThat(context.getBean(ListenerRegistry.class).all()).hasSize(3);
            // The nightly purge, named after the service (AC-10).
            assertThat(context.getBeansOfType(com.sparta.platform.jobs.PurgeRegistration.class).values())
                    .extracting(com.sparta.platform.jobs.PurgeRegistration::name)
                    .containsExactly("chat.purge-processed-events");
        });
    }

    @Test
    void aMissingAccountIdStopsStartUpNamingIt() {
        service().run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                .hasMessageContaining("sparta.aws.account-id"));
    }

    @Test
    void aServiceWithoutHandlersStartsNoPoller() {
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(SERVICE)).withPropertyValues(SETTINGS)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(ListenerContainers.class).pollers()).isEmpty();
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class Typo {
        @Bean
        Object typo() {
            return new Object() {
                @SpartaListener(queue = "sparta-chat--video-event", type = "video.published")
                void onPublished(Envelope<VideoPublished> event) {
                }
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class WrongPayload {
        @Bean
        Object wrongPayload() {
            return new Object() {
                @SpartaListener(queue = Channels.CHAT_VIDEO_EVENTS, type = EventTypes.Names.VIDEO_PUBLISHED)
                void onPublished(Envelope<AccountRenamed> event) {
                }
            };
        }
    }

    @Test
    void aHandlerWhosePayloadIsNotItsTypesRecordStopsStartUp() {                              // CON-01
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(SERVICE))
                .withUserConfiguration(WrongPayload.class).withPropertyValues(SETTINGS)
                .withPropertyValues("sparta.aws.account-id=000000000000")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("video.published carries com.sparta.contracts.events.VideoPublished, "
                                + "not com.sparta.contracts.events.AccountRenamed"));
    }

    @Test
    void aHandlerForAQueueThatIsNotInEventsYamlStopsStartUpNamingTheQueue() {                // AC-11
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(SERVICE))
                .withUserConfiguration(Typo.class).withPropertyValues(SETTINGS)
                .withPropertyValues("sparta.aws.account-id=000000000000")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("unknown queue sparta-chat--video-event")
                        .hasMessageContaining("onPublished"));
    }

    @Test
    void anotherServicesQueueStopsStartUp() {
        service().withPropertyValues("sparta.aws.account-id=000000000000", "spring.application.name=notification")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("is chat's queue, not notification's"));
    }

    @Test
    void theMigrateOnlyRunGetsNoListener() {
        service().withPropertyValues("sparta.migrate-only=true").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(ListenerContainers.class).doesNotHaveBean(MessageHandling.class);
        });
    }

    @Test
    void aMissingSettingStopsStartUpNamingIt() {
        service().withPropertyValues("sparta.aws.account-id=000000000000", "sparta.listener.concurrency=")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("sparta.listener.concurrency"));
    }
}
