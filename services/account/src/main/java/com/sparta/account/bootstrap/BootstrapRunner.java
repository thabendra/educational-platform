package com.sparta.account.bootstrap;

import java.util.function.IntConsumer;

import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.NonNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import com.sparta.account.bootstrap.SuperAdminBootstrap.Outcome;
import com.sparta.account.bootstrap.SuperAdminBootstrap.Refused;

/**
 * The bootstrap Job's work (ACC-21, decision D103 a): Account started with the profile bootstrap
 * (application-bootstrap.yml: no web or gRPC server, no outbox relay) runs {@link SuperAdminBootstrap} once and
 * exits: 0 when the Super Admin exists with a link sent or not needed, 1 when the email failed or the set-up is wrong
 * (the deploy shows it; a later run sends a new link).
 */
@Slf4j
@Component
@Profile("bootstrap")
public class BootstrapRunner implements ApplicationRunner {

    private final SuperAdminBootstrap bootstrap;
    private final String adminEmail;
    private final IntConsumer exit;

    @Autowired
    public BootstrapRunner(SuperAdminBootstrap bootstrap,
            @Value("${sparta.account.bootstrap.admin-email:}") String adminEmail,
            ConfigurableApplicationContext context) {
        this(bootstrap, adminEmail, code -> System.exit(SpringApplication.exit(context, () -> code)));
    }

    BootstrapRunner(SuperAdminBootstrap bootstrap, String adminEmail, IntConsumer exit) {
        this.bootstrap = bootstrap;
        this.adminEmail = adminEmail;
        this.exit = exit;
    }

    @Override
    public void run(@NonNull ApplicationArguments args) {
        exit.accept(exitCode());
    }

    /** 0 or 1; why it failed is logged as bootstrap.failed (never the email). */
    int exitCode() {
        try {
            return bootstrap.run(adminEmail) == Outcome.EMAIL_FAILED ? 1 : 0;
        } catch (Refused e) {
            failed(e.getMessage());
            return 1;
        } catch (RuntimeException e) {   // the database, say: its text may hold a value, so only its kind
            failed(e.getClass().getSimpleName());
            return 1;
        }
    }

    private static void failed(String reason) {
        log.atError().addKeyValue("event", "bootstrap.failed").addKeyValue("reason", reason).log("bootstrap.failed");
    }
}
