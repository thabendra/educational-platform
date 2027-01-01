package com.sparta.engagement.grpc;

import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.sparta.contracts.engagement.v1.ListSubscribersRequest;
import com.sparta.contracts.engagement.v1.ListSubscribersResponse;
import com.sparta.contracts.engagement.v1.SubscribedChannelsResponse;
import com.sparta.contracts.engagement.v1.SubscriptionLookupServiceGrpc;
import com.sparta.contracts.engagement.v1.UserRequest;
import com.sparta.engagement.subscriptions.SubscriberSettings;
import com.sparta.engagement.subscriptions.SubscriptionLookups;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.grpc.CallerContext;

import io.grpc.stub.StreamObserver;

/**
 * SubscriptionLookupService (contracts/proto/sparta/engagement/v1/engagement.proto, ENG-08), by the rules of
 * {@link SubscriptionLookups}.
 *
 * <ul>
 *   <li>GetSubscribedChannels, for video's home feed (§5.11; Video fails open): the channel ids the customer follows,
 *       at most 1,000, newest first, without DELETED channels. user_id not a UUID: FIELD_INVALID user_id.</li>
 *   <li>ListSubscribers, for notification's fan-out (§8.7): user ids in user_id order; page_size 0 is
 *       engagement.subscribers.max-page-size (500), below 0 or above it FIELD_INVALID page_size; after is the last
 *       user id of the page before ("" the start, else a UUID or FIELD_INVALID after); next_cursor "" at the end.
 *       Suspended customers are included (FR-CM-08).</li>
 *   <li>Only those callers reach each method: the mesh's route for it (deploy/platform/allowed-calls.yaml, D230 a). A
 *       call for a user (x-user-id, GraphQL's kind) is PERMISSION_DENIED FORBIDDEN (D233 a).</li>
 * </ul>
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class SubscriptionLookupGrpcService extends SubscriptionLookupServiceGrpc.SubscriptionLookupServiceImplBase {

    private final SubscriptionLookups lookups;
    private final int maxPageSize;

    public SubscriptionLookupGrpcService(SubscriptionLookups lookups, SubscriberSettings settings) {
        this.lookups = lookups;
        this.maxPageSize = settings.maxPageSize();
    }

    @Override
    public void getSubscribedChannels(UserRequest request, StreamObserver<SubscribedChannelsResponse> reply) {
        serviceCallOnly();
        UUID user = uuid(request.getUserId(), "user_id");
        SubscribedChannelsResponse.Builder answer = SubscribedChannelsResponse.newBuilder();
        lookups.channels(user).forEach(id -> answer.addChannelIds(id.toString()));
        reply.onNext(answer.build());
        reply.onCompleted();
    }

    @Override
    public void listSubscribers(ListSubscribersRequest request, StreamObserver<ListSubscribersResponse> reply) {
        serviceCallOnly();
        UUID channel = uuid(request.getChannelId(), "channel_id");
        UUID after = request.getAfter().isBlank() ? null : uuid(request.getAfter(), "after");
        int size = request.getPageSize();
        if (size < 0 || size > maxPageSize) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "page_size");
        }
        SubscriptionLookups.Subscribers page = lookups.subscribers(channel, after, size == 0 ? maxPageSize : size);
        ListSubscribersResponse.Builder answer = ListSubscribersResponse.newBuilder()
                .setNextCursor(page.next() == null ? "" : page.next().toString());
        page.userIds().forEach(id -> answer.addUserIds(id.toString()));
        reply.onNext(answer.build());
        reply.onCompleted();
    }

    private static void serviceCallOnly() {
        if (CallerContext.current().hasUser()) {
            throw new SpartaException(ErrorCode.FORBIDDEN);
        }
    }

    private static UUID uuid(String value, String field) {
        try {
            return UUID.fromString(value.strip());
        } catch (IllegalArgumentException e) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, field);
        }
    }
}
