package com.sparta.platform.conventions;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * The idempotency record store of every service that has platform-web and a database (CON-04). The gateway and the
 * BFF have no database and get none.
 *
 * <p>Off in migrate-only mode (the Flyway Job of PLT-01). The idempotency_record table comes from classpath:db/web,
 * which the platform starter adds to Flyway's locations when this library is present. The daily purge is
 * {@link IdempotencyPurgeAutoConfiguration}.
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration",
        "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
        "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration"})
@ConditionalOnBean({NamedParameterJdbcTemplate.class, PlatformTransactionManager.class})
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class IdempotencyAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    IdempotencyStore spartaIdempotencyStore(NamedParameterJdbcTemplate jdbc) {
        return new IdempotencyStore(jdbc);
    }
}
