package com.sparta.engagement.grpc;

import java.util.UUID;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.grpc.CallerContext;

/**
 * Who an EngagementService call is for: the user GraphQL acts for, from the x-user-id and x-user-role metadata the
 * starter's interceptor put in {@link CallerContext}. GraphQL's {@code @auth} checks the role first; Engagement checks
 * again (NFR-SE-04), as Account and Video do.
 *
 * <ul>
 *   <li>No user, or no role: UNAUTHENTICATED (gRPC UNAUTHENTICATED).</li>
 *   <li>Another role than the method allows: FORBIDDEN (gRPC PERMISSION_DENIED).</li>
 * </ul>
 */
public final class Callers {

    public static final String CUSTOMER = "CUSTOMER";

    private Callers() {
    }

    /** The customer the call is for (the friends are customers only, §5.14). */
    public static UUID customerId() {
        CallerContext caller = CallerContext.current();
        if (!caller.hasUser() || caller.role() == null) {
            throw new SpartaException(ErrorCode.UNAUTHENTICATED);
        }
        if (!CUSTOMER.equals(caller.role())) {
            throw new SpartaException(ErrorCode.FORBIDDEN);
        }
        return UUID.fromString(caller.userId());   // CallerContext keeps only a well-formed UUID
    }

    /**
     * For a read any logged-in role may make (ENG-07 GetSubscriptionStates): the customer's id, or null for another
     * role, whose own state is always empty. No user, or no role: UNAUTHENTICATED.
     */
    public static UUID customerOrNull() {
        CallerContext caller = CallerContext.current();
        if (!caller.hasUser() || caller.role() == null) {
            throw new SpartaException(ErrorCode.UNAUTHENTICATED);
        }
        return CUSTOMER.equals(caller.role()) ? UUID.fromString(caller.userId()) : null;
    }
}
