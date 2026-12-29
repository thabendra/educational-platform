package com.sparta.account.profile;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.sparta.account.grpc.Callers.Caller;
import com.sparta.account.user.User;
import com.sparta.account.user.UserRepository;
import com.sparta.account.user.UserStatus;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

/**
 * The logged-in user's own profile (ACC-11, FR-PF-01, FR-PF-06): read here, edited by customers (step 2).
 *
 * <p>Only the caller's own row, by the id their token carried. A token outlives its account by up to 60 s (removed,
 * suspended, or a row that is gone): that is UNAUTHENTICATED, as if the session had ended (decision D27 a). The role
 * shown is the row's.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class ProfileService {

    private final UserRepository users;

    public ProfileService(UserRepository users) {
        this.users = users;
    }

    /** The caller's account, when it is ACTIVE. */
    public User me(Caller caller) {
        return users.findById(caller.userId()).filter(user -> user.getStatus() == UserStatus.ACTIVE)
                .orElseThrow(() -> new SpartaException(ErrorCode.UNAUTHENTICATED));
    }
}
