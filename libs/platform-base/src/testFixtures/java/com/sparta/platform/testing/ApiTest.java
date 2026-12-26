package com.sparta.platform.testing;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a test of one contract operation (PLT-09, NFR-MA-10). deploy/ci/test-coverage.py fails the build when an
 * operation of a done spec has none. The id is the spec's own string: {@code startSignup} (REST operationId),
 * {@code Mutation.startUpload} (GraphQL), {@code VideoService/GetWatchVideo} (gRPC), {@code account.created} (event),
 * {@code messageSend} (WebSocket / SSE message).
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
@Repeatable(ApiTest.List.class)
public @interface ApiTest {

    String value();

    @Documented
    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.METHOD, ElementType.TYPE})
    @interface List {
        ApiTest[] value();
    }
}
