package com.sparta.video;

import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.GenericContainer;

/** Redis for the Video tests: the version the local setup runs (deploy/local/versions.env, REDIS_IMAGE). */
public final class TestRedis {

    public static final String IMAGE = "redis:7.4.12-alpine";

    private TestRedis() {
    }

    @SuppressWarnings("resource")   // closed by the Testcontainers extension
    public static GenericContainer<?> create() {
        return new GenericContainer<>(IMAGE).withExposedPorts(6379);
    }

    /** The settings that point Video at it. */
    public static void settings(DynamicPropertyRegistry registry, GenericContainer<?> redis) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    /** A template on the container, for tests that build the classes by hand. Close the factory after. */
    public static StringRedisTemplate template(GenericContainer<?> redis) {
        LettuceConnectionFactory factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(redis.getHost(), redis.getMappedPort(6379)));
        factory.afterPropertiesSet();
        factory.start();
        return new StringRedisTemplate(factory);
    }
}
