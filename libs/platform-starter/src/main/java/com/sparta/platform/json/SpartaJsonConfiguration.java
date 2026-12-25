package com.sparta.platform.json;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.TimeZone;

import org.springframework.beans.factory.ObjectProvider;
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

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.ser.std.StdSerializer;
import tools.jackson.databind.json.JsonMapper;

/**
 * The two Jackson mappers of PLT-01:
 * <ul>
 *   <li>{@code lenientMapper} (the default, @Primary): ignores unknown fields. Used for events, SQS
 *       messages, Redis values and AWS replies, because events only ever add fields (NFR-CO-08).</li>
 *   <li>{@code restRequestMapper}: refuses unknown fields. Used only to read REST request bodies, so a
 *       client typo is a 400 FIELD_INVALID naming the field.</li>
 * </ul>
 * Times ({@link Instant}) are written in UTC with exactly three digits of milliseconds and Z, for
 * example 2026-11-22T10:15:30.123Z (PLT-03); any ISO-8601 time is accepted when reading.
 */
@AutoConfiguration(before = JacksonAutoConfiguration.class)
public class SpartaJsonConfiguration {

    public static final String LENIENT = "lenientMapper";
    public static final String REST_REQUEST = "restRequestMapper";

    @Bean
    JsonMapperBuilderCustomizer spartaJsonDefaults() {
        return builder -> builder
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .defaultTimeZone(TimeZone.getTimeZone("UTC"))
                .addModule(new SimpleModule("sparta-times").addSerializer(Instant.class, new UtcMillis()));
    }

    /**
     * Instant as UTC with exactly three digits of milliseconds and Z. Java alone writes as many digits as
     * the value has (none, 3, 6 or 9; PostgreSQL keeps microseconds), so the shape would change from
     * value to value. Extra digits are cut, never rounded, so a time is never moved later.
     */
    public static final class UtcMillis extends StdSerializer<Instant> {

        public static final DateTimeFormatter FORMAT =
                DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

        public UtcMillis() {
            super(Instant.class);
        }

        @Override
        public void serialize(Instant value, JsonGenerator gen, SerializationContext context) {
            gen.writeString(FORMAT.format(value));
        }
    }

    @Bean(LENIENT)
    @Primary
    JsonMapper lenientMapper(JsonMapper.Builder builder) {
        return builder.build();
    }

    @Bean(REST_REQUEST)
    JsonMapper restRequestMapper(@Qualifier(LENIENT) JsonMapper lenientMapper,
            ObjectProvider<RestRequestCustomizer> customizers) {
        JsonMapper.Builder builder = lenientMapper.rebuild().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        customizers.orderedStream().forEach(customizer -> customizer.customize(builder));
        return builder.build();
    }

    /**
     * Changes only the mapper of REST request bodies, not the lenient one of events, Redis and AWS replies.
     * platform-web adds its TextNormalizer with one (CON-04).
     */
    @FunctionalInterface
    public interface RestRequestCustomizer {
        void customize(JsonMapper.Builder builder);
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
