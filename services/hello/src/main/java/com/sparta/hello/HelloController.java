package com.sparta.hello;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import com.sparta.platform.config.SpartaServiceProperties;
import com.sparta.platform.conventions.Idempotent;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.id.Ids;

import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * The hello sample service. Besides a greeting it has one endpoint per platform behaviour the
 * acceptance criteria check: a database endpoint (PLT-01 AC-2), one that fails (AC-4) and a slow one
 * (AC-8). The pings show the PLT-03 data rules: ids from Ids.newId(), common columns, and an edit that
 * checks the version the client last saw (409 EDIT_CONFLICT when someone saved first).
 */
@RestController
@RequestMapping("/hello")
public class HelloController {

    public record Greeting(String message, Instant time) {
    }

    public record NewPing(@NotBlank @Size(max = 200) String note) {
    }

    /** version: the one the client last saw; the change is refused if the row has moved on. */
    public record ChangePing(@NotBlank @Size(max = 200) String note, @NotNull Long version) {
    }

    public record Ping(UUID id, String note, long version, Instant createdAt, Instant updatedAt) {
        static Ping of(HelloPing p) {
            return new Ping(p.getId(), p.getNote(), p.getVersion(), p.getCreatedAt(), p.getUpdatedAt());
        }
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

    /**
     * With an Idempotency-Key, a retry gets the same 201 and the same ping, and no second ping is saved (CON-04).
     * Without one it works as before: the key is optional here, so earlier clients keep working.
     */
    @PostMapping("/pings")
    @ResponseStatus(HttpStatus.CREATED)
    @Idempotent(scope = "hello.addPing", required = false)
    public Ping addPing(@Valid @RequestBody NewPing body) {
        return Ping.of(pings.save(new HelloPing(Ids.newId(), body.note())));
    }

    @GetMapping("/pings/{id}")
    public Ping getPing(@PathVariable UUID id) {
        return Ping.of(pings.findById(id).orElseThrow(() -> new SpartaException(ErrorCode.NOT_FOUND)));
    }

    /**
     * Optimistic locking as every feature does it: the client sends the version it last saw. A different
     * version means someone saved first; if two saves pass this check at the same moment, Hibernate's
     * own version check stops the second. Both are 409 EDIT_CONFLICT, and nothing is overwritten.
     */
    @PutMapping("/pings/{id}")
    @Transactional
    public Ping changePing(@PathVariable UUID id, @Valid @RequestBody ChangePing body) {
        HelloPing ping = pings.findById(id).orElseThrow(() -> new SpartaException(ErrorCode.NOT_FOUND));
        if (ping.getVersion() != body.version()) {
            throw new SpartaException(ErrorCode.EDIT_CONFLICT);
        }
        ping.changeNote(body.note());
        return Ping.of(pings.saveAndFlush(ping)); // flush: the reply shows the new version and updatedAt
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
