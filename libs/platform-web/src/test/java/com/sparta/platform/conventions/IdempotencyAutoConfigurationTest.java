package com.sparta.platform.conventions;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;

import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.sparta.platform.jobs.PurgeRegistration;

import tools.jackson.databind.json.JsonMapper;

/** Which services get the store and the purge (no database is touched: the beans are only made). */
class IdempotencyAutoConfigurationTest {

    final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(IdempotencyAutoConfiguration.class,
                    IdempotencyPurgeAutoConfiguration.class))
            .withPropertyValues("spring.application.name=video", "sparta.idempotency.retention-hours=24")
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build());

    ApplicationContextRunner withDatabase() {
        DataSource dataSource = new DriverManagerDataSource("jdbc:postgresql://localhost:1/none");
        return runner
                .withBean(NamedParameterJdbcTemplate.class, () -> new NamedParameterJdbcTemplate(dataSource))
                .withBean(PlatformTransactionManager.class, () -> new DataSourceTransactionManager(dataSource));
    }

    @Test
    void noDatabaseMeansNoStore() {   // the gateway and the BFF
        runner.run(context -> assertThat(context).hasNotFailed()
                .doesNotHaveBean(IdempotencyStore.class).doesNotHaveBean(PurgeRegistration.class)
                .doesNotHaveBean(RedisIdempotencyStore.class));
    }

    @Test
    void aServiceWithADatabaseAndJobsGetsTheStoreAndTheDailyPurge() {
        withDatabase().run(context -> {
            assertThat(context).hasSingleBean(IdempotencyStore.class).hasSingleBean(IdempotentRunner.class);
            PurgeRegistration purge = context.getBean(PurgeRegistration.class);
            assertThat(purge.name()).isEqualTo("video.purge-idempotency");
            assertThat(purge.table()).isEqualTo("idempotency_record");
            assertThat(purge.timeColumn()).isEqualTo("created_at");
            assertThat(purge.retention()).isEqualTo(Duration.ofHours(24));
        });
    }

    @Test
    void withoutPlatformJobsTheStoreStillStartsWithNoPurge() {
        withDatabase().withClassLoader(new FilteredClassLoader("com.sparta.platform.jobs"))
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(IdempotencyStore.class)
                        .doesNotHaveBean("spartaIdempotencyPurge"));
    }

    @Test
    void aMissingRetentionStopsStartUpNamingTheSetting() {
        withDatabase().withPropertyValues("sparta.idempotency.retention-hours=")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .hasMessageContaining("sparta.idempotency.retention-hours"));
    }

    @Test
    void aServiceWithRedisGetsTheRedisStoreWithTheRetention() {
        runner.withBean(StringRedisTemplate.class,
                        () -> new StringRedisTemplate(new LettuceConnectionFactory()))   // never connects here
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(RedisIdempotencyStore.class)
                        .hasSingleBean(IdempotentRunner.class).doesNotHaveBean(IdempotencyStore.class));
    }

    @Test
    void withoutSpringDataRedisThereIsNoRedisStore() {
        runner.withClassLoader(new FilteredClassLoader("org.springframework.data.redis"))
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean("spartaRedisIdempotencyStore"));
    }

    @Test
    void migrateOnlyModeMakesNothing() {
        withDatabase().withPropertyValues("sparta.migrate-only=true")
                .run(context -> assertThat(context).doesNotHaveBean(IdempotencyStore.class)
                        .doesNotHaveBean(PurgeRegistration.class));
    }
}
