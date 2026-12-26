package com.sparta.gateway;

import java.net.URI;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;

/**
 * Spring Cloud Gateway's routes, one per {@link RouteTable} route: its path and method go to its target's URL
 * (sparta.gateway.targets.*) unchanged, the same path, method and body (AC-1). Start-up fails when a route names a
 * target without a URL.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GatewayProperties.class)
public class GatewayRoutes {

    @Bean
    RouteTable routeTable(GatewayProperties properties) {
        RouteTable table = RouteTable.load();
        Set<String> missing = new TreeSet<>();
        for (RouteTable.Route route : table.routes()) {
            if (!properties.targets().containsKey(route.target())) {
                missing.add(route.target());
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException("no URL for the route target(s) " + missing
                    + ": set sparta.gateway.targets.<name> (contracts/config/config-catalogue.yaml)");
        }
        return table;
    }

    @Bean
    RouteLocator contractRoutes(RouteLocatorBuilder builder, RouteTable table, GatewayProperties properties) {
        RouteLocatorBuilder.Builder routes = builder.routes();
        for (RouteTable.Route route : table.routes()) {
            URI target = properties.targets().get(route.target());
            HttpMethod[] methods = route.methods().stream().map(HttpMethod::valueOf).toArray(HttpMethod[]::new);
            routes.route(route.id(), r -> r.path(route.path()).and().method(methods).uri(target));
        }
        return routes.build();
    }
}
