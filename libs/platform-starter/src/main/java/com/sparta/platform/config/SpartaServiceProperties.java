package com.sparta.platform.config;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * The shared.service.* settings of contracts/config/config-catalogue.yaml.
 * No value is written here: defaults come from the catalogue, environment variables override them.
 * A missing value stops start-up with a message naming the setting.
 */
@Validated
@ConfigurationProperties("sparta.service")
public record SpartaServiceProperties(
        @NotNull @Positive Integer httpPort,
        @NotNull @Positive Integer grpcPort,
        @NotNull @Positive Integer managementPort,
        @NotNull @Positive Integer shutdownGraceSec,
        @NotNull @Positive Integer prestopSleepSec,
        @NotNull @Positive Long maxRequestBytes,
        @NotNull @Positive Integer dbPoolSize,
        @NotNull @Positive Long dbConnectTimeoutMs,
        @NotNull @Positive Long dbStatementTimeoutMs,
        @NotNull @Positive Long jobStatementTimeoutMs,
        @NotNull @Positive Long redisCommandTimeoutMs,
        @NotNull @Positive Long redisConnectTimeoutMs) {
}
