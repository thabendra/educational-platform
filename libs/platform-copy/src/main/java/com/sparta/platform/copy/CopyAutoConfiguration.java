package com.sparta.platform.copy;

import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.autoconfigure.endpoint.condition.ConditionalOnAvailableEndpoint;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import com.sparta.platform.jobs.JobLock;
import com.sparta.platform.jobs.JobsAutoConfiguration;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * Switches the copy library on in every service that has it and a database (PLT-06): {@link Copies}, for the
 * listeners of the feature specs, {@link ResyncJobs}, which makes each copy's resync job and runs it at start-up
 * when the copy is empty, and {@link ResyncEndpoint} (POST /actuator/resync/{table}) when it is exposed. Settings
 * come from {@link CopyProperties}; lease names start with spring.application.name.
 *
 * <p>Off in migrate-only mode. The copy trigger function comes from classpath:db/copy, which the platform starter adds
 * to Flyway's locations when this library is present (job_lock comes along with platform-jobs).
 */
@AutoConfiguration(after = JobsAutoConfiguration.class, afterName = {
        "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration",
        "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
        "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration",
        "org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration"})
@ConditionalOnBean({JdbcTemplate.class, PlatformTransactionManager.class, JobLock.class})
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
@EnableConfigurationProperties(CopyProperties.class)
public class CopyAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    Copies spartaCopies(JdbcTemplate jdbc, ObjectProvider<MeterRegistry> registry, ObjectProvider<Clock> clock) {
        return new Copies(jdbc, registry.getIfAvailable(SimpleMeterRegistry::new),
                clock.getIfAvailable(Clock::systemUTC));
    }

    @Bean
    @ConditionalOnMissingBean
    ResyncJobs spartaResyncJobs(Environment environment, Copies copies, JobLock lock,
            PlatformTransactionManager transactions, JdbcTemplate jdbc, ObjectProvider<MeterRegistry> registry,
            CopyProperties settings) {
        return new ResyncJobs(environment.getRequiredProperty("spring.application.name"), copies, lock, transactions,
                jdbc, registry.getIfAvailable(SimpleMeterRegistry::new), settings);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnAvailableEndpoint
    ResyncEndpoint spartaResyncEndpoint(ResyncJobs resyncs) {
        return new ResyncEndpoint(resyncs);
    }
}
