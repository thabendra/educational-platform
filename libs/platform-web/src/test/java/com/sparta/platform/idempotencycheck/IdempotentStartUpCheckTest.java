package com.sparta.platform.idempotencycheck;

import static org.assertj.core.api.Assertions.assertThat;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import com.sparta.contracts.account.v1.AccountServiceGrpc;
import com.sparta.contracts.account.v1.CreateVendorRequest;
import com.sparta.contracts.account.v1.Vendor;
import com.sparta.contracts.hello.v1.HelloServiceGrpc;
import com.sparta.contracts.hello.v1.SayHelloRequest;
import com.sparta.contracts.hello.v1.SayHelloResponse;
import com.sparta.platform.conventions.Idempotent;
import com.sparta.platform.conventions.IdempotencyAutoConfiguration;
import com.sparta.platform.conventions.IdempotencyPurgeAutoConfiguration;

import io.grpc.stub.StreamObserver;
import tools.jackson.databind.json.JsonMapper;

/**
 * A wrong @Idempotent stops start-up, naming the method and the reason (CON-04). Its own package: the controllers
 * here are wrong on purpose and must not be found by another test's component scan.
 */
class IdempotentStartUpCheckTest {

    @RestController
    public static class Fine {
        @PostMapping("/fine")
        @Idempotent(scope = "test.fine")
        public String fine() {
            return "ok";
        }
    }

    @RestController
    public static class InRedis {
        @PostMapping("/redis")
        @Idempotent(scope = "test.redis", store = Idempotent.Store.REDIS)
        public String redis() {
            return "ok";
        }
    }

    @RestController
    public static class WithResponseEntity {
        @PostMapping("/entity")
        @Idempotent(scope = "test.entity")
        public ResponseEntity<String> entity() {
            return ResponseEntity.ok("ok");
        }
    }

    @RestController
    public static class BlankScope {
        @PostMapping("/blank")
        @Idempotent(scope = " ")
        public String blank() {
            return "ok";
        }
    }

    public static class GrpcFine extends AccountServiceGrpc.AccountServiceImplBase {
        @Override
        @Idempotent(scope = "test.createVendor")
        public void createVendor(CreateVendorRequest request, StreamObserver<Vendor> reply) {
            reply.onNext(Vendor.getDefaultInstance());
            reply.onCompleted();
        }
    }

    /** SayHelloRequest has no idempotency_key: there is no key to read. */
    public static class GrpcWithoutKey extends HelloServiceGrpc.HelloServiceImplBase {
        @Override
        @Idempotent(scope = "test.sayHello")
        public void sayHello(SayHelloRequest request, StreamObserver<SayHelloResponse> reply) {
            reply.onNext(SayHelloResponse.getDefaultInstance());
            reply.onCompleted();
        }
    }

    @Component
    public static class NotAController {
        @Idempotent(scope = "test.plain")
        public String plain() {
            return "ok";
        }
    }

    final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(IdempotencyAutoConfiguration.class,
                    IdempotencyPurgeAutoConfiguration.class))
            .withPropertyValues("spring.application.name=web", "sparta.idempotency.retention-hours=24")
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build());

    ApplicationContextRunner withDatabase() {
        DataSource dataSource = new DriverManagerDataSource("jdbc:postgresql://localhost:1/none");
        return runner
                .withBean(NamedParameterJdbcTemplate.class, () -> new NamedParameterJdbcTemplate(dataSource))
                .withBean(PlatformTransactionManager.class, () -> new DataSourceTransactionManager(dataSource));
    }

    @Test
    void aRestHandlerInAServiceWithADatabaseAndJobsStarts() {
        withDatabase().withBean(Fine.class).run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void aGrpcMethodWhoseRequestHasAKeyStarts() {
        withDatabase().withBean(GrpcFine.class).run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void aGrpcMethodWhoseRequestHasNoKeyStopsStartUp() {
        withDatabase().withBean(GrpcWithoutKey.class).run(context -> assertThat(context).hasFailed().getFailure()
                .hasMessageContaining("GrpcWithoutKey.sayHello").hasMessageContaining("idempotency_key"));
    }

    @Test
    void noDatabaseStopsStartUp() {   // e.g. @Idempotent in the BFF
        runner.withBean(Fine.class).run(context -> assertThat(context).hasFailed().getFailure()
                .hasMessageContaining("Fine.fine").hasMessageContaining("no database"));
    }

    @Test
    void noPlatformJobsStopsStartUp() {   // nothing would purge idempotency_record
        withDatabase().withBean(Fine.class).withClassLoader(new FilteredClassLoader("com.sparta.platform.jobs"))
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasMessageContaining("platform-jobs"));
    }

    @Test
    void theRedisStoreNeedsRedis() {
        withDatabase().withBean(InRedis.class).run(context -> assertThat(context).hasFailed().getFailure()
                .hasMessageContaining("InRedis.redis").hasMessageContaining("no Redis"));
    }

    @Test
    void theRedisStoreNeedsNeitherADatabaseNorPlatformJobs() {   // e.g. ACC-03 start sign-up
        runner.withBean(StringRedisTemplate.class,
                        () -> new StringRedisTemplate(new LettuceConnectionFactory()))   // never connects here.withBean(InRedis.class)
                .withClassLoader(new FilteredClassLoader("com.sparta.platform.jobs"))
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void aResponseEntityStopsStartUp() {
        withDatabase().withBean(WithResponseEntity.class).run(context -> assertThat(context).hasFailed()
                .getFailure()
                .hasMessageContaining("@ResponseStatus"));
    }

    @Test
    void aBlankScopeStopsStartUp() {
        withDatabase().withBean(BlankScope.class).run(context -> assertThat(context).hasFailed().getFailure()
                .hasMessageContaining("scope"));
    }

    @Test
    void aMethodOutsideAControllerStopsStartUp() {
        withDatabase().withBean(NotAController.class).run(context -> assertThat(context).hasFailed().getFailure()
                .hasMessageContaining("NotAController.plain").hasMessageContaining("gRPC"));
    }

    @Test
    void everyProblemIsNamedAtOnce() {
        withDatabase().withBean(InRedis.class).withBean(BlankScope.class)
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasMessageContaining("InRedis.redis").hasMessageContaining("BlankScope.blank"));
    }

    @Test
    void migrateOnlyModeChecksNothing() {   // the Flyway Job starts the service without the store
        runner.withBean(Fine.class).withPropertyValues("sparta.migrate-only=true")
                .run(context -> assertThat(context).hasNotFailed());
    }
}
