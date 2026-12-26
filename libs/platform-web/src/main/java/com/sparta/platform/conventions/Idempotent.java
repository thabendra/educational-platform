package com.sparta.platform.conventions;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a create, or an action that must not happen twice (CON-04, NFR-DI-02). The same Idempotency-Key again
 * within 24 h gets the stored reply and nothing is done again; the same key with other details is 409
 * IDEMPOTENCY_KEY_REUSED; the same key while the first request still runs is 409 REQUEST_IN_PROGRESS.
 *
 * <pre>{@code
 * @PostMapping("/pings")
 * @ResponseStatus(HttpStatus.CREATED)
 * @Idempotent(scope = "hello.addPing")
 * public Ping addPing(@Valid @RequestBody NewPing body) { ... }
 * }</pre>
 *
 * On a REST handler of a {@code @RestController}: it returns its body (not a ResponseEntity) and states its status
 * with {@code @ResponseStatus}; the key is the Idempotency-Key header. On a unary gRPC method of a service
 * implementation: the key is the request's {@code idempotency_key} field (GraphQL forwards it), and the method replies
 * before it returns. The handler runs in one transaction with the idempotency record; a business error
 * (a {@code SpartaException} the client must change something for) is stored and replayed too, while an unexpected
 * error leaves no record, so a retry runs again. Checked at start-up.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface Idempotent {

    /** The operation, e.g. {@code video.startUpload}: keys are scoped to it and to the caller. At most 80 characters. */
    String scope();

    /** Where the record lives: the service's database (the default) or, for operations that write no rows, Redis. */
    Store store() default Store.DATABASE;

    /** False: a request without a key runs as if the annotation were not there. A key that is not a UUID is refused. */
    boolean required() default true;

    enum Store {
        /** The idempotency_record table, written in the operation's own transaction. */
        DATABASE,
        /** idem:{scope}:{owner}:{key} in the service's Redis, for operations that write no database rows. */
        REDIS
    }
}
