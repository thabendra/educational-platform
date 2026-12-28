package com.sparta.platform.data;

import static org.assertj.core.api.Assertions.assertThat;

import com.sparta.platform.config.SpartaServiceProperties;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.TimeoutOptions;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

/**
 * Each Redis command gives up after shared.service.redis-command-timeout-ms, through Lettuce's TimeoutOptions, while
 * getting the connection has the longer connect timeout (ACC-03, found on kind). Account's SignupApiTest checks the
 * same on a real, paused Redis.
 */
class SpartaRedisTimeoutTest {

    @Test
    void everyCommandGetsTheCommandTimeout() {
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("settings", settings(200L));
        var options = ClientOptions.builder();

        var settings = beans.getBeanProvider(SpartaServiceProperties.class);
        new SpartaDataConfiguration.Redis().spartaRedisCommandTimeout(settings).customize(options);

        TimeoutOptions timeouts = options.build().getTimeoutOptions();
        assertThat(timeouts.isTimeoutCommands()).isTrue();
        assertThat(timeouts.getSource().getTimeUnit().toMillis(timeouts.getSource().getTimeout(null))).isEqualTo(200);
    }

    private static SpartaServiceProperties settings(long commandTimeoutMs) {
        return new SpartaServiceProperties(8080, 9090, 8081, 30, 5, 1_048_576L, 10, 2000L, 5000L, 60_000L,
                commandTimeoutMs, 2000L);
    }
}
