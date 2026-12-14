package com.sparta.platform.lifecycle;

import java.util.Optional;

import com.sparta.platform.web.InFlightRequests;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.info.BuildProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;

/**
 * Start and stop of a service (PLT-01):
 * <ul>
 *   <li>service.started log with version, commit id and start-up time;</li>
 *   <li>on shutdown, readiness turns DOWN before the web server stops, and service.stopping is logged
 *       with the number of requests still running.</li>
 * </ul>
 */
public class LifecycleEvents {

    private static final Logger log = LoggerFactory.getLogger(LifecycleEvents.class);

    private final Environment environment;
    private final ObjectProvider<BuildProperties> build;
    private final ObjectProvider<InFlightRequests> inFlight;

    public LifecycleEvents(Environment environment, ObjectProvider<BuildProperties> build,
            ObjectProvider<InFlightRequests> inFlight) {
        this.environment = environment;
        this.build = build;
        this.inFlight = inFlight;
        TermSignalExit.install();
    }

    @EventListener
    public void started(ApplicationReadyEvent event) {
        Optional<BuildProperties> info = Optional.ofNullable(build.getIfAvailable());
        log.atInfo()
                .addKeyValue("event", "service.started")
                .addKeyValue("version", info.map(BuildProperties::getVersion).orElse("unknown"))
                .addKeyValue("commitId", info.map(b -> b.get("commitId")).orElse("unknown"))
                .addKeyValue("startupMs", event.getTimeTaken() != null ? event.getTimeTaken().toMillis() : null)
                .log("service.started");
    }

    @EventListener
    public void stopping(ContextClosedEvent event) {
        ApplicationContext context = event.getApplicationContext();
        if (context.getParent() != null) {
            return; // the management child context closes too; log once
        }
        AvailabilityChangeEvent.publish(context, ReadinessState.REFUSING_TRAFFIC);
        InFlightRequests requests = inFlight.getIfAvailable();
        log.atInfo()
                .addKeyValue("event", "service.stopping")
                .addKeyValue("service", environment.getProperty("spring.application.name"))
                .addKeyValue("inFlightRequests", requests != null ? requests.current() : 0)
                .log("service.stopping");
    }
}
