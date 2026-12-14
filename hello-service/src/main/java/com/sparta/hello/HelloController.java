package com.sparta.hello;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import com.sparta.platform.config.SpartaServiceProperties;
import com.sparta.platform.web.RequestIds;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * The hello sample service. Besides a greeting it has one endpoint per platform behaviour the
 * acceptance criteria check: a database endpoint (AC-2), one that fails (AC-4) and a slow one (AC-8).
 */
@RestController
@RequestMapping("/hello")
public class HelloController {

    public record Greeting(String message, Instant time) {
    }

    public record NewPing(@NotBlank @Size(max = 200) String note) {
    }

    public record Ping(UUID id, String note, Instant createdAt) {
    }

    public record PingCount(long count) {
    }

    private final HelloPingRepository pings;
    private final SpartaServiceProperties settings;
    private final Clock clock;

    public HelloController(HelloPingRepository pings, SpartaServiceProperties settings) {
        this.pings = pings;
        this.settings = settings;
        this.clock = Clock.systemUTC();
    }

    @GetMapping
    public Greeting hello() {
        return new Greeting("Hello from SPARTA", clock.instant());
    }

    /** Needs the database: 503 SERVICE_UNAVAILABLE while PostgreSQL is down. */
    @GetMapping("/pings")
    public PingCount countPings() {
        return new PingCount(pings.count());
    }

    @PostMapping("/pings")
    @ResponseStatus(HttpStatus.CREATED)
    public Ping addPing(@Valid @RequestBody NewPing body) {
        HelloPing saved = pings.save(new HelloPing(UUID.fromString(RequestIds.newId()), body.note(), clock.instant()));
        return new Ping(saved.getId(), saved.getNote(), saved.getCreatedAt());
    }

    /** Always fails: shows the 500 INTERNAL_ERROR reply and the ERROR log. */
    @GetMapping("/fail")
    public Greeting fail() {
        throw new IllegalStateException("hello/fail was called on purpose");
    }

    /** Answers after ms milliseconds (at most the shutdown grace time): shows graceful shutdown. */
    @GetMapping("/slow")
    public Greeting slow(@RequestParam long ms) throws InterruptedException {
        long capped = Math.min(Math.max(ms, 0), Duration.ofSeconds(settings.shutdownGraceSec()).toMillis());
        Thread.sleep(capped);
        return new Greeting("Hello after " + capped + " ms", clock.instant());
    }
}
