package com.sparta.platform;

import java.sql.SQLTransientConnectionException;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import jakarta.validation.Valid;
import jakarta.persistence.OptimisticLockException;
import jakarta.validation.constraints.NotBlank;

import com.sparta.platform.core.data.OptimisticUpdate;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;

import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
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

        @GetMapping("/t/taken")
        Reply taken() {
            throw new SpartaException(ErrorCode.USERNAME_TAKEN, "username", Map.of("secretDetail", "s3cr3t-value"));
        }

        @GetMapping("/t/resend")
        Reply resend() {
            throw new SpartaException(ErrorCode.RESEND_TOO_SOON, null, Map.of("retryAfterSec", 42));
        }

        /** CON-03 AC-5: the same error on every channel. */
        @GetMapping("/t/rate-limited")
        Reply rateLimited() {
            throw new SpartaException(ErrorCode.RATE_LIMITED, null, Map.of("retryAfterSec", 30));
        }

        @GetMapping("/t/internal")
        Reply internal() {
            throw new SpartaException(ErrorCode.INTERNAL_ERROR);
        }

        /** What Spring Data throws when Hibernate's version check fails (AC-4). */
        @GetMapping("/t/conflict")
        Reply conflict() {
            throw new ObjectOptimisticLockingFailureException("com.sparta.example.Example",
                    "0190f5c2-1d2e-7a3b-8c4d-5e6f7a8b9c0d");
        }

        /** What a plain EntityManager flush throws. */
        @GetMapping("/t/conflict-jpa")
        Reply conflictJpa() {
            throw new OptimisticLockException("Row was updated or deleted by another transaction");
        }

        /** A native UPDATE whose version check matched no row (AC-5). */
        @GetMapping("/t/conflict-native")
        Reply conflictNative() {
            OptimisticUpdate.requireOneRow(0);
            return new Reply("unreachable", Instant.EPOCH);
        }

        /** A unique key the feature did not handle (AC-11): the driver's text holds SQL and the value. */
        @GetMapping("/t/unique")
        Reply unique() {
            var server = new ServerErrorMessage("SERROR\0C23505\0Mduplicate key value violates unique constraint "
                    + "\"users_email_uk\"\0DKey (email)=(anna@example.com) already exists.\0nusers_email_uk\0");
            throw new DataIntegrityViolationException(
                    "could not execute statement [insert into users (email,id) values (?,?)]", new PSQLException(server));
        }

        @GetMapping("/t/db-down")
        Reply dbDown() {
            throw new RuntimeException("query failed",
                    new SQLTransientConnectionException("Connection is not available, request timed out"));
        }
    }
}
