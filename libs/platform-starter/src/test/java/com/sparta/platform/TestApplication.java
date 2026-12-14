package com.sparta.platform;

import java.sql.SQLTransientConnectionException;
import java.time.Instant;
import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;

import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** A tiny service used by the starter's own tests. */
@SpringBootApplication
public class TestApplication {

    public record Item(String name) {
    }

    public record Body(@NotBlank String name, Integer count, List<Item> items) {
    }

    public record Reply(String name, Instant at) {
    }

    @RestController
    static class TestController {

        @GetMapping("/t/ok")
        Reply ok() {
            return new Reply("ok", Instant.parse("2026-01-02T03:04:05Z"));
        }

        @PostMapping("/t/body")
        Reply body(@Valid @RequestBody Body body) {
            return new Reply(body.name(), Instant.parse("2026-01-02T03:04:05Z"));
        }

        @GetMapping("/t/param")
        Reply param(@RequestParam int size) {
            return new Reply("size " + size, Instant.parse("2026-01-02T03:04:05Z"));
        }

        @GetMapping("/t/boom")
        Reply boom() {
            throw new IllegalStateException("secret internal detail");
        }

        @GetMapping("/t/db-down")
        Reply dbDown() {
            throw new RuntimeException("query failed",
                    new SQLTransientConnectionException("Connection is not available, request timed out"));
        }
    }
}
