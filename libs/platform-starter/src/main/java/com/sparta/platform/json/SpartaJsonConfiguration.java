package com.sparta.platform.json;

import java.util.TimeZone;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.http.converter.autoconfigure.ServerHttpMessageConvertersCustomizer;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The two Jackson mappers of PLT-01:
 * <ul>
 *   <li>{@code lenientMapper} (the default, @Primary): ignores unknown fields. Used for events, SQS
 *       messages, Redis values and AWS replies, because events only ever add fields (NFR-CO-08).</li>
 *   <li>{@code restRequestMapper}: refuses unknown fields. Used only to read REST request bodies, so a
 *       client typo is a 400 FIELD_INVALID naming the field.</li>
 * </ul>
 * Times are ISO-8601 in UTC.
 */
@AutoConfiguration(before = JacksonAutoConfiguration.class)
public class SpartaJsonConfiguration {

    public static final String LENIENT = "lenientMapper";
    public static final String REST_REQUEST = "restRequestMapper";

    @Bean
    JsonMapperBuilderCustomizer spartaJsonDefaults() {
        return builder -> builder
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .defaultTimeZone(TimeZone.getTimeZone("UTC"));
    }

    @Bean(LENIENT)
    @Primary
    JsonMapper lenientMapper(JsonMapper.Builder builder) {
        return builder.build();
    }

    @Bean(REST_REQUEST)
    JsonMapper restRequestMapper(@Qualifier(LENIENT) JsonMapper lenientMapper) {
        return lenientMapper.rebuild().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    static class RestBodies {

        /** Runs last, so the strict mapper is the one Spring MVC uses for JSON bodies. */
        @Bean
        @Order(Ordered.LOWEST_PRECEDENCE)
        ServerHttpMessageConvertersCustomizer spartaRestRequestConverter(
                @Qualifier(REST_REQUEST) JsonMapper restRequestMapper) {
            return builder -> builder.withJsonConverter(new JacksonJsonHttpMessageConverter(restRequestMapper));
        }
    }
}
