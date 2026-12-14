package com.sparta.platform.grpc;

import io.grpc.health.v1.HealthCheckResponse.ServingStatus;
import io.grpc.protobuf.services.HealthStatusManager;

import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.event.EventListener;

/**
 * grpc.health.v1 Health/Check follows readiness only: SERVING when readiness is UP, NOT_SERVING before
 * start-up ends and while shutting down. It never looks at the database (PLT-01).
 */
public class GrpcHealthBridge {

    private final HealthStatusManager health;

    public GrpcHealthBridge(HealthStatusManager health) {
        this.health = health;
        health.setStatus(HealthStatusManager.SERVICE_NAME_ALL_SERVICES, ServingStatus.NOT_SERVING);
    }

    @EventListener
    public void readinessChanged(AvailabilityChangeEvent<ReadinessState> event) {
        ServingStatus status = event.getState() == ReadinessState.ACCEPTING_TRAFFIC
                ? ServingStatus.SERVING : ServingStatus.NOT_SERVING;
        health.setStatus(HealthStatusManager.SERVICE_NAME_ALL_SERVICES, status);
    }
}
