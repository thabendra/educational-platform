package com.sparta.platform.testing;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks an access-control test of one contract operation for one role (PLT-09, NFR-MA-10): an allowed role gets
 * success, another role gets FORBIDDEN (gRPC PERMISSION_DENIED), {@link #NO_TOKEN} gets UNAUTHENTICATED.
 * deploy/ci/test-coverage.py checks that a GraphQL field with {@code @auth(roles: [...])} has one for every allowed
 * role, one for a role that isn't allowed and one without a token; a secured REST operation one with a role and one
 * without a token.
 *
 * <pre>{@code @AccessTest(value = "Mutation.startUpload", role = "VENDOR")}</pre>
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
@Repeatable(AccessTest.List.class)
public @interface AccessTest {

    /** The role of a call without a token. */
    String NO_TOKEN = "NONE";

    /** The operation id, as for {@link ApiTest}. */
    String value();

    /** A role name of the contracts (CUSTOMER, VENDOR, ...) or {@link #NO_TOKEN}. */
    String role();

    @Documented
    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.METHOD, ElementType.TYPE})
    @interface List {
        AccessTest[] value();
    }
}
