package com.sparta.gateway;

import java.net.URI;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The gateway's settings (sparta.gateway.*, defaults in contracts/config/config-catalogue.yaml).
 *
 * @param targets each route target's base URL, by service name (http://account:8080 in the cluster)
 */
@ConfigurationProperties("sparta.gateway")
public record GatewayProperties(Map<String, URI> targets) {

    public GatewayProperties {
        targets = targets == null ? Map.of() : Map.copyOf(targets);
    }
}
