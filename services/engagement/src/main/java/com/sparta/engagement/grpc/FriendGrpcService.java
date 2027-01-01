package com.sparta.engagement.grpc;

import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.sparta.contracts.engagement.v1.AreFriendsRequest;
import com.sparta.contracts.engagement.v1.AreFriendsResponse;
import com.sparta.contracts.engagement.v1.FriendServiceGrpc;
import com.sparta.engagement.friends.FriendStore;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.grpc.CallerContext;

import io.grpc.stub.StreamObserver;

/**
 * FriendService (contracts/proto/sparta/engagement/v1/engagement.proto, ENG-06, §5.9): Chat asks AreFriends before a
 * group invite and again on its accept, with a deadline of 1 s, 2 attempts, failing closed.
 *
 * <ul>
 *   <li>friends is true only for a FRIENDS row of the pair; PENDING, DECLINED, no row, the same id twice and unknown
 *       ids are false. Read from the primary each time, at most 500 ms in the database (D225 a): slower, or a down
 *       database, is UNAVAILABLE SERVICE_UNAVAILABLE, and Chat refuses with FRIEND_CHECK_UNAVAILABLE.</li>
 *   <li>user_a or user_b not a UUID: INVALID_ARGUMENT FIELD_INVALID on that field.</li>
 *   <li>Only chat reaches this method: the mesh's route for it lists chat alone (deploy/platform/allowed-calls.yaml,
 *       D223 a). A service-to-service call carries no user, so a call for a user (x-user-id, GraphQL's kind) is
 *       PERMISSION_DENIED FORBIDDEN (D224 a). {@link CallerContext} keeps a role only with a user.</li>
 * </ul>
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class FriendGrpcService extends FriendServiceGrpc.FriendServiceImplBase {

    private final FriendStore store;

    public FriendGrpcService(FriendStore store) {
        this.store = store;
    }

    @Override
    public void areFriends(AreFriendsRequest request, StreamObserver<AreFriendsResponse> reply) {
        if (CallerContext.current().hasUser()) {
            throw new SpartaException(ErrorCode.FORBIDDEN);
        }
        UUID a = id(request.getUserA(), "user_a");
        UUID b = id(request.getUserB(), "user_b");
        reply.onNext(AreFriendsResponse.newBuilder().setFriends(store.areFriends(a, b)).build());
        reply.onCompleted();
    }

    private static UUID id(String value, String field) {
        try {
            return UUID.fromString(value.strip());
        } catch (IllegalArgumentException e) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, field);
        }
    }
}
