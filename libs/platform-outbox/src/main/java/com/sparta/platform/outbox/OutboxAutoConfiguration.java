package com.sparta.platform.outbox;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import com.sparta.platform.json.SpartaJsonConfiguration;

import tools.jackson.databind.json.JsonMapper;

/**
 * Switches the outbox on in every service that has this library and a database (PLT-04): the
 * {@link Outbox} writer, with settings from {@link OutboxProperties}. The relay comes in a later step.
 *
 * <p>Off in migrate-only mode (the Flyway Job of PLT-01). The outbox table comes from classpath:db/outbox,
 * which the platform starter adds to Flyway's locations when this library is present.
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration",
        "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
        "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration",
        "com.sparta.platform.json.SpartaJsonConfiguration"})
@ConditionalOnBean({NamedParameterJdbcTemplate.class, PlatformTransactionManager.class})
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
@EnableConfigurationProperties(OutboxProperties.class)
public class OutboxAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    Outbox spartaOutbox(NamedParameterJdbcTemplate jdbc, @Qualifier(SpartaJsonConfiguration.LENIENT) JsonMapper mapper,
            OutboxProperties settings) {
        return new Outbox(jdbc, mapper, settings.maxPayloadBytes());
    }
}
