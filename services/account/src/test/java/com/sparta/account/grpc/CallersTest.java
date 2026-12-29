package com.sparta.account.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import com.sparta.account.grpc.Callers.Caller;
import com.sparta.account.jwt.Role;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.grpc.CallerContext;

class CallersTest {

    final UUID user = UUID.randomUUID();

    @Test
    void theUserAndRoleOfTheCall() {
        assertThat(as(user.toString(), "VENDOR", () -> Callers.user())).isEqualTo(new Caller(user, Role.VENDOR));
    }

    @Test
    void anAllowedRolePasses_anotherIsForbidden() {
        assertThat(as(user.toString(), "CUSTOMER", () -> Callers.user(Role.CUSTOMER)).role()).isEqualTo(Role.CUSTOMER);
        assertThat(as(user.toString(), "SUPER_ADMIN", () -> Callers.user(Role.CUSTOMER, Role.SUPER_ADMIN)).role())
                .isEqualTo(Role.SUPER_ADMIN);

        assertThat(code(() -> as(user.toString(), "VENDOR", () -> Callers.user(Role.CUSTOMER))))
                .isEqualTo(ErrorCode.FORBIDDEN);
    }

    @Test
    void noUserNoRoleOrARoleOfNoContractIsUnauthenticated() {
        assertThat(code(() -> Callers.user())).as("outside any call").isEqualTo(ErrorCode.UNAUTHENTICATED);
        assertThat(code(() -> as(null, "CUSTOMER", () -> Callers.user()))).isEqualTo(ErrorCode.UNAUTHENTICATED);
        assertThat(code(() -> as("not-a-uuid", "CUSTOMER", () -> Callers.user()))).isEqualTo(ErrorCode.UNAUTHENTICATED);
        assertThat(code(() -> as(user.toString(), null, () -> Callers.user()))).isEqualTo(ErrorCode.UNAUTHENTICATED);
        assertThat(code(() -> as(user.toString(), "KING", () -> Callers.user()))).isEqualTo(ErrorCode.UNAUTHENTICATED);
        assertThat(code(() -> as(user.toString(), "KING", () -> Callers.user(Role.CUSTOMER))))
                .as("unauthenticated before forbidden").isEqualTo(ErrorCode.UNAUTHENTICATED);
    }

    private static <T> T as(String userId, String role, Supplier<T> work) {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<RuntimeException> failure = new AtomicReference<>();
        CallerContext.of(userId, role, null).run(() -> {
            try {
                result.set(work.get());
            } catch (RuntimeException e) {
                failure.set(e);
            }
        });
        if (failure.get() != null) {
            throw failure.get();
        }
        return result.get();
    }

    private static ErrorCode code(Runnable work) {
        return catchThrowableOfType(SpartaException.class, work::run).code();
    }
}
