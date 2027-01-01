package com.sparta.video.grpc;

import java.util.UUID;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.grpc.CallerContext;

/**
 * Who a VideoService call is for: the user GraphQL acts for, from the x-user-id and x-user-role metadata the starter's
 * interceptor put in {@link CallerContext}. GraphQL's {@code @auth} checks the role first; Video checks again
 * (NFR-SE-04), as Account does.
 *
 * <ul>
 *   <li>No user, or no role: UNAUTHENTICATED (gRPC UNAUTHENTICATED).</li>
 *   <li>Another role than the method allows: FORBIDDEN (gRPC PERMISSION_DENIED).</li>
 * </ul>
 */
public final class Callers {

    public static final String VENDOR = "VENDOR";

    private Callers() {
    }

    public static final String CUSTOMER = "CUSTOMER";
    public static final String SUPER_ADMIN = "SUPER_ADMIN";

    /** The vendor the call is for (their own videos only, FR-VL-02). */
    public static UUID vendorId() {
        return user(VENDOR);
    }

    /** The customer the call is for (their own history only, VID-11). */
    public static UUID customerId() {
        return user(CUSTOMER);
    }

    /** The Super Admin the call is for (the Vendors page's counts, VID-21, D188 a). */
    public static UUID superAdmin() {
        return user(SUPER_ADMIN);
    }

    private static UUID user(String role) {
        CallerContext caller = CallerContext.current();
        if (!caller.hasUser() || caller.role() == null) {
            throw new SpartaException(ErrorCode.UNAUTHENTICATED);
        }
        if (!role.equals(caller.role())) {
            throw new SpartaException(ErrorCode.FORBIDDEN);
        }
        return UUID.fromString(caller.userId());   // CallerContext keeps only a well-formed UUID
    }
}
