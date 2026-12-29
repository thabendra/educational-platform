package com.sparta.account.user;

import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;

import com.sparta.contracts.account.v1.AccountStatus;
import com.sparta.contracts.account.v1.AccountSyncItem;
import com.sparta.contracts.account.v1.AccountSyncPage;
import com.sparta.contracts.account.v1.AccountSyncServiceGrpc;
import com.sparta.contracts.common.v1.Role;
import com.sparta.contracts.common.v1.SyncPageRequest;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import io.grpc.stub.StreamObserver;

/**
 * AccountSyncService/ListAccountsForSync (contracts/proto/sparta/account/v1/account.proto, ACC-04): the pages the
 * resync jobs of Video, Engagement and Chat rebuild their user copies from (PLT-06, §7.1). Only they may call it: the
 * mesh rule account :grpc (PLT-11). Every account, in id order, removed ones too (so copies mark them DELETED); never
 * the email or the password hash (NFR-PR-01).
 *
 * <p>page_size follows SyncPageRequest: 0 (unset) or less is 500, above 1000 is 1000 (decision D15 a). An after_id
 * that is not a UUID is INVALID_ARGUMENT FIELD_INVALID. A down database is UNAVAILABLE SERVICE_UNAVAILABLE (the
 * platform's handler); the job tries again later.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class AccountSyncGrpcService extends AccountSyncServiceGrpc.AccountSyncServiceImplBase {

    static final int DEFAULT_PAGE = 500;
    static final int MAX_PAGE = 1000;

    /** Below every UUIDv7 (Ids.newId), so an empty after_id starts at the first account. */
    private static final UUID START = new UUID(0, 0);

    private final UserRepository users;

    public AccountSyncGrpcService(UserRepository users) {
        this.users = users;
    }

    @Override
    public void listAccountsForSync(SyncPageRequest request, StreamObserver<AccountSyncPage> reply) {
        int size = pageSize(request.getPageSize());
        List<User> page = users.findByIdGreaterThanOrderByIdAsc(after(request.getAfterId()), Limit.of(size));
        AccountSyncPage.Builder answer = AccountSyncPage.newBuilder();
        page.forEach(user -> answer.addItems(item(user)));
        if (page.size() == size) {
            answer.setNextAfterId(page.getLast().getId().toString());
        }
        reply.onNext(answer.build());
        reply.onCompleted();
    }

    static int pageSize(int asked) {
        return asked <= 0 ? DEFAULT_PAGE : Math.min(asked, MAX_PAGE);
    }

    private static UUID after(String afterId) {
        if (afterId.isEmpty()) {
            return START;
        }
        try {
            return UUID.fromString(afterId);
        } catch (IllegalArgumentException e) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "after_id");
        }
    }

    static AccountSyncItem item(User user) {
        AccountSyncItem.Builder item = AccountSyncItem.newBuilder()
                .setUserId(user.getId().toString())
                .setRole(Role.valueOf(user.getRole().name()))
                .setStatus(AccountStatus.valueOf(user.getStatus().name()))
                .setVersion(user.getVersion())
                .setContentRightsAccepted(user.getRightsAcceptedAt() != null);
        if (user.getUsername() != null) {
            item.setUsername(user.getUsername());
        }
        if (user.getFirstName() != null) {
            item.setFirstName(user.getFirstName());
        }
        if (user.getLastName() != null) {
            item.setLastName(user.getLastName());
        }
        if (user.getVendorName() != null) {
            item.setVendorName(user.getVendorName());
        }
        return item.build();
    }
}
