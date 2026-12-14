package com.sparta.hello;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * AC-8 (without the Linkerd proxy, which needs kind): a 3-second request in flight when shutdown starts
 * still completes with 200, readiness turns DOWN, and service.stopping is logged.
 */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class GracefulShutdownTest {

    @Container
    static PostgreSQLContainer db = HelloPostgres.create();

    @Test
    void requestInFlightFinishesBeforeTheProcessStops(CapturedOutput output) throws Exception {
        ConfigurableApplicationContext context = new SpringApplication(HelloApplication.class)
                .run(HelloPostgres.args(HelloPostgres.settings(db)));
        int port = ((WebServerApplicationContext) context).getWebServer().getPort();
        ApplicationAvailability availability = context.getBean(ApplicationAvailability.class);
        assertThat(availability.getReadinessState()).isEqualTo(ReadinessState.ACCEPTING_TRAFFIC);

        CompletableFuture<HttpResponse<String>> slow = HttpClient.newHttpClient().sendAsync(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/hello/slow?ms=3000")).build(),
                HttpResponse.BodyHandlers.ofString());
        Thread.sleep(500); // the request is now running

        long start = System.nanoTime();
        context.close(); // what SIGTERM does
        long closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        HttpResponse<String> reply = slow.get(10, TimeUnit.SECONDS);
        assertThat(reply.statusCode()).isEqualTo(200);
        assertThat(reply.body()).contains("Hello after 3000 ms");
        assertThat(closeMs).isGreaterThan(1000).isLessThan(20_000);
        assertThat(availability.getReadinessState()).isEqualTo(ReadinessState.REFUSING_TRAFFIC);
        assertThat(output.getOut()).contains("\"event\":\"service.stopping\"").contains("\"inFlightRequests\":1");
    }
}
