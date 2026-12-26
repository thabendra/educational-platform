package com.sparta.platform.conventions;

import java.time.Duration;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import com.sparta.platform.jobs.PurgeJob;
import com.sparta.platform.jobs.PurgeRegistration;

/**
 * The daily purge of idempotency_record (CON-04 alternative flow "record older than 24 h", PLT-07): records older
 * than shared.idempotency.retention-hours are deleted by the job {@code <service>.purge-idempotency}.
 *
 * <p>Only in services with the store and libs/platform-jobs, which platform-web does not bring along. Its own
 * auto-configuration, not a nested class, so a service without platform-jobs never loads a class that names it.
 */
@AutoConfiguration(after = IdempotencyAutoConfiguration.class)
@ConditionalOnClass(name = "com.sparta.platform.jobs.PurgeRegistration")
@ConditionalOnBean(IdempotencyStore.class)
public class IdempotencyPurgeAutoConfiguration {

    static final String RETENTION = "sparta.idempotency.retention-hours";

    @Bean
    PurgeRegistration spartaIdempotencyPurge(Environment environment) {
        Integer hours = environment.getProperty(RETENTION, Integer.class);
        if (hours == null || hours <= 0) {
            throw new IllegalStateException("missing or wrong setting " + RETENTION + ": " + hours);
        }
        return idempotencyPurge(environment.getRequiredProperty("spring.application.name"), Duration.ofHours(hours));
    }

    /** Job names start with the service (PLT-07), e.g. video.purge-idempotency. */
    static PurgeRegistration idempotencyPurge(String service, Duration retention) {
        return PurgeJob.register(service + ".purge-idempotency", "idempotency_record", "created_at", retention, "");
    }
}
