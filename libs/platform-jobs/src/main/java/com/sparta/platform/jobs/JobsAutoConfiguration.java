package com.sparta.platform.jobs;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.random.RandomGenerator;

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

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * Switches the jobs library on in every service that has it and a database (PLT-07): the job lock, the
 * purge runner, the job metrics, the scheduler of {@link SpartaJob} methods and {@link PurgeRegistration}
 * beans, and the jobs management endpoint. Settings come from {@link JobsProperties}.
 *
 * <p>Off in migrate-only mode (the Flyway Job of PLT-01 starts the service only to migrate).
 * The job_lock table comes from classpath:db/jobs, which the platform starter adds to Flyway's locations
 * when this library is present.
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration",
        "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
        "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration",
        "org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration"})
@ConditionalOnBean({JdbcTemplate.class, PlatformTransactionManager.class})
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
@EnableConfigurationProperties(JobsProperties.class)
public class JobsAutoConfiguration {

    /** The pod's name in job_lock.locked_by: Kubernetes sets HOSTNAME to the pod name. */
    static String podName(Environment environment) {
        String hostname = environment.getProperty("HOSTNAME");
        if (hostname != null && !hostname.isBlank()) {
            return hostname;
        }
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "unknown";
        }
    }

    @Bean
    @ConditionalOnMissingBean
    JobLock spartaJobLock(JdbcTemplate jdbc, JobsProperties settings, Environment environment) {
        return new JobLock(jdbc, podName(environment), settings.jobs().lease(), settings.jobs().renewEvery());
    }

    @Bean
    @ConditionalOnMissingBean
    PurgeRunner spartaPurgeRunner(JdbcTemplate jdbc, PlatformTransactionManager transactions,
            JobsProperties settings) {
        return new PurgeRunner(jdbc, transactions, settings.purge().batchSize(), settings.purge().pause(),
                settings.purge().maxRun(), settings.service().jobStatementTimeout());
    }

    @Bean
    @ConditionalOnMissingBean
    JobMetrics spartaJobMetrics(ObjectProvider<MeterRegistry> registry, JdbcTemplate jdbc) {
        return new JobMetrics(registry.getIfAvailable(SimpleMeterRegistry::new), jdbc);
    }

    /** Static: a BeanPostProcessor is made before the other beans; it takes them later, at start. */
    @Bean
    static JobScheduler spartaJobScheduler(ObjectProvider<JobLock> lock, ObjectProvider<PurgeRunner> purgeRunner,
            ObjectProvider<JobMetrics> metrics, ObjectProvider<JobsProperties> settings) {
        return new JobScheduler(lock, purgeRunner, metrics, settings, RandomGenerator.getDefault());
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnAvailableEndpoint
    JobsEndpoint spartaJobsEndpoint(JobScheduler scheduler, JdbcTemplate jdbc) {
        return new JobsEndpoint(scheduler, jdbc);
    }
}
