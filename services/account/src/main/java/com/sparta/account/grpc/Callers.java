package com.sparta.account.grpc;

import java.util.Arrays;
import java.util.UUID;

import com.sparta.account.jwt.Role;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.grpc.CallerContext;

/**
 * Who an AccountService call is for (decision D24 a): the user GraphQL acts for, from the x-user-id and x-user-role
 * metadata that the starter's interceptor put in {@link CallerContext}. GraphQL's {@code @auth} checks the role first;
 * Account checks again (NFR-SE-04).
 *
 * <ul>
 *   <li>No user, or a role Account doesn't know: UNAUTHENTICATED (gRPC UNAUTHENTICATED).</li>
 *   <li>A role the method doesn't allow: FORBIDDEN (gRPC PERMISSION_DENIED).</li>
 * </ul>
 */
public final class Callers {

    /** The user a call is for, with the role their access token carried. */
    public record Caller(UUID userId, Role role) {
    }

    private Callers() {
    }

    /** The caller of the gRPC call being served, of any role. */
    public static Caller user() {
        CallerContext context = CallerContext.current();
        if (!context.hasUser() || context.role() == null) {
            throw new SpartaException(ErrorCode.UNAUTHENTICATED);
        }
        try {
            return new Caller(UUID.fromString(context.userId()), Role.valueOf(context.role()));
        } catch (IllegalArgumentException e) {   // a role of no contract
            throw new SpartaException(ErrorCode.UNAUTHENTICATED);
        }
    }

    /** The caller, who must have one of these roles. */
    public static Caller user(Role... allowed) {
        Caller caller = user();
        if (!Arrays.asList(allowed).contains(caller.role())) {
            throw new SpartaException(ErrorCode.FORBIDDEN);
        }
        return caller;
    }
}
