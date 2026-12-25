package com.sparta.platform.grpc.client;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * Gives a service that has libs/platform-grpc-client its {@link GrpcClients} (CON-02).
 *
 * <ul>
 *   <li>The caller is OTEL_SERVICE_NAME (the service's name everywhere, PLT-08), else spring.application.name.</li>
 *   <li>The shared.grpc.* settings of contracts/config/config-catalogue.yaml, which Spring has as
 *       {@code sparta.grpc.*} (env SPARTA_GRPC_*), tune the defaults of client-policies.yaml.</li>
 *   <li>A target's channel is its Kubernetes Service, or {@code sparta.grpc.targets.<target>} when set.</li>
 * </ul>
 *
 * A broken policy file, a bad setting or a missing caller name stops the start.
 */
@AutoConfiguration(afterName = "org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration")
public class GrpcClientsAutoConfiguration {

    static final String SETTINGS_PREFIX = "sparta.grpc.";
    static final String TARGETS_PREFIX = "sparta.grpc.targets.";
    static final String GRPC_PORT = "sparta.service.grpc-port";
    static final int DEFAULT_GRPC_PORT = 9090;   // the catalogue's shared.service.grpc-port

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    ClusterChannels spartaGrpcChannels(Environment environment) {
        return new ClusterChannels(target -> environment.getProperty(TARGETS_PREFIX + target),
                environment.getProperty(GRPC_PORT, Integer.class, DEFAULT_GRPC_PORT));
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    GrpcClients spartaGrpcClients(Environment environment, ClusterChannels channels,
                                  ObjectProvider<MeterRegistry> meters) {
        return new GrpcClients(caller(environment), ClientPolicies.load(settings(environment)), channels,
                meters.getIfAvailable(SimpleMeterRegistry::new));
    }

    /** This service's name as a caller. */
    static String caller(Environment environment) {
        for (String name : new String[] {"OTEL_SERVICE_NAME", "spring.application.name"}) {
            String value = environment.getProperty(name);
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        throw new IllegalStateException("GrpcClients needs this service's name: set OTEL_SERVICE_NAME "
                + "(or spring.application.name)");
    }

    /** The shared.grpc.* settings that are set, under the names ClientPolicies knows them by. */
    static Map<String, String> settings(Environment environment) {
        Map<String, String> settings = new LinkedHashMap<>();
        for (String name : ClientPolicies.SETTINGS.keySet()) {
            String key = SETTINGS_PREFIX + name.substring("shared.grpc.".length());
            String value = environment.getProperty(key);
            if (value != null) {
                settings.put(name, value);
            }
        }
        return settings;
    }
}
