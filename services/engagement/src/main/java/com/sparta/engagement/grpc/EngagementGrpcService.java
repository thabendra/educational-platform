package com.sparta.engagement.grpc;

import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.common.v1.PersonCard;
import com.sparta.contracts.engagement.v1.FindPeopleRequest;
import com.sparta.contracts.engagement.v1.FindPeopleResponse;
import com.sparta.contracts.engagement.v1.PersonResult;
import com.sparta.contracts.engagement.v1.EngagementServiceGrpc;
import com.sparta.contracts.engagement.v1.Relation;
import com.sparta.contracts.engagement.v1.RelationState;
import com.sparta.engagement.friends.FriendRequests;
import com.sparta.engagement.friends.FriendRequests.Sent;
import com.sparta.engagement.friends.FriendStore.Person;
import com.sparta.engagement.people.PeopleSearch;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * EngagementService (contracts/proto/sparta/engagement/v1/engagement.proto), which GraphQL calls for the user it acts
 * for. Each spec adds its methods; the others answer UNIMPLEMENTED until then.
 *
 * <p>ENG-03, SendFriendRequest (CUSTOMER only): the id must be a UUID (FIELD_INVALID id); the rules of
 * {@link FriendRequests}. The reply is the recipient's card and the relation: REQUEST_SENT, or FRIENDS when they were
 * friends already or the request crossed theirs. Each send is counted in engagement_friend_requests_total by result:
 * sent, repeat, crossed, limit (PENDING_LIMIT or FRIEND_LIMIT) or declined_recently.
 *
 * <p>ENG-02, FindPeople (CUSTOMER only): the rules of {@link PeopleSearch}; each result's card and my relation to them.
 * Timed in engagement_find_people_seconds. The text is never logged.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class EngagementGrpcService extends EngagementServiceGrpc.EngagementServiceImplBase {

    static final String REQUESTS_METRIC = "engagement.friend.requests";
    static final String FIND_PEOPLE_METRIC = "engagement.find.people";

    private final FriendRequests friends;
    private final PeopleSearch people;
    private final MeterRegistry meters;

    public EngagementGrpcService(FriendRequests friends, PeopleSearch people, MeterRegistry meters) {
        this.friends = friends;
        this.people = people;
        this.meters = meters;
    }

    @Override
    public void findPeople(FindPeopleRequest request, StreamObserver<FindPeopleResponse> reply) {
        UUID me = Callers.customerId();
        List<PeopleSearch.Found> found = meters.timer(FIND_PEOPLE_METRIC).record(() -> people.find(me,
                request.getText()));
        FindPeopleResponse.Builder answer = FindPeopleResponse.newBuilder();
        found.forEach(f -> answer.addItems(PersonResult.newBuilder().setPerson(card(f.person()))
                .setRelation(f.relation())));
        reply.onNext(answer.build());
        reply.onCompleted();
    }

    @Override
    public void sendFriendRequest(IdRequest request, StreamObserver<RelationState> reply) {
        UUID me = Callers.customerId();
        UUID person = id(request.getId());
        Sent sent;
        try {
            sent = friends.send(me, person);
        } catch (SpartaException e) {
            if (e.code() == ErrorCode.PENDING_LIMIT || e.code() == ErrorCode.FRIEND_LIMIT) {
                count("limit");
            } else if (e.code() == ErrorCode.DECLINED_RECENTLY) {
                count("declined_recently");
            }   // NOT_FOUND and the rest are no request: not counted
            throw e;
        }
        count(switch (sent.outcome()) {
            case SENT -> "sent";
            case REPEAT -> "repeat";
            case CROSSED -> "crossed";
        });
        reply.onNext(RelationState.newBuilder().setPerson(card(sent.person()))
                .setRelation(sent.relation() == FriendRequests.Relation.FRIENDS ? Relation.FRIENDS
                        : Relation.REQUEST_SENT)
                .build());
        reply.onCompleted();
    }

    private void count(String result) {
        meters.counter(REQUESTS_METRIC, "result", result).increment();
    }

    /** A person as the contract's card; a name the copy does not have yet is "". */
    static PersonCard card(Person person) {
        return PersonCard.newBuilder().setId(person.id().toString())
                .setUsername(text(person.username())).setFirstName(text(person.firstName()))
                .setLastName(text(person.lastName())).build();
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    private static UUID id(String id) {
        try {
            return UUID.fromString(id.strip());
        } catch (IllegalArgumentException e) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "id");
        }
    }
}
