package com.sparta.gateway;

import java.util.Map;
import java.util.TreeMap;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * The number of every rate limit the route table names (GW-03), read once at start-up from sparta.<setting>
 * (defaults in contracts/config/config-catalogue.yaml, NFR-MA-09). A setting that is missing or not above 0 stops
 * the start, naming it: a typo never becomes "no limit".
 */
@Component
public class RateLimitSettings {

    private final Map<String, Integer> limits = new TreeMap<>();

    public RateLimitSettings(RouteTable routes, Environment environment) {
        for (RouteTable.Route route : routes.routes()) {
            for (RouteTable.Limit limit : route.limits()) {
                limits.computeIfAbsent(limit.setting(), name -> read(environment, name, route.id()));
            }
        }
    }

    private static int read(Environment environment, String setting, String routeId) {
        String key = "sparta." + setting;
        Integer value = environment.getProperty(key, Integer.class);
        if (value == null || value <= 0) {
            throw new IllegalStateException("rate limit " + key + " (route " + routeId
                    + ") must be a number above 0, not " + environment.getProperty(key)
                    + ": see contracts/config/config-catalogue.yaml");
        }
        return value;
    }

    /** The limit of a setting the route table names. */
    public int limit(String setting) {
        Integer value = limits.get(setting);
        if (value == null) {
            throw new IllegalArgumentException("no route names the rate limit " + setting);
        }
        return value;
    }
}
