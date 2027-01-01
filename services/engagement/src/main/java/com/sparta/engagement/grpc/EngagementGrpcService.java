package com.sparta.engagement.grpc;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.sparta.contracts.common.v1.IdRequest;
import com.sparta.contracts.common.v1.PageInfo;
import com.sparta.contracts.common.v1.PageRequest;
import com.sparta.contracts.common.v1.PersonCard;
import com.sparta.contracts.engagement.v1.FindPeopleRequest;
import com.sparta.contracts.engagement.v1.FindPeopleResponse;
import com.sparta.contracts.engagement.v1.FriendEntry;
import com.sparta.contracts.engagement.v1.FriendPage;
import com.sparta.contracts.engagement.v1.FriendRequest;
import com.sparta.contracts.engagement.v1.FriendRequestPage;
import com.sparta.contracts.engagement.v1.FriendRequestsRequest;
import com.sparta.contracts.engagement.v1.RequestDirection;
import com.sparta.contracts.engagement.v1.SearchPageRequest;
import com.sparta.contracts.engagement.v1.PersonResult;
import com.sparta.contracts.engagement.v1.EngagementServiceGrpc;
import com.sparta.contracts.engagement.v1.Relation;
import com.sparta.contracts.engagement.v1.RelationState;
import com.sparta.engagement.friends.FriendAnswers;
import com.sparta.engagement.friends.FriendAnswers.Action;
import com.sparta.engagement.friends.FriendAnswers.Answer;
import com.sparta.engagement.friends.FriendLists;
import com.sparta.engagement.friends.FriendRequests;
import com.sparta.engagement.friends.FriendRequests.Sent;
import com.sparta.engagement.friends.FriendStore.Person;
import com.sparta.engagement.people.PeopleSearch;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import com.google.protobuf.Timestamp;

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
 *
 * <p>ENG-04, AcceptFriendRequest, DeclineFriendRequest and CancelFriendRequest (CUSTOMER only): the rules of
 * {@link FriendAnswers}; the other person's card and the relation after it (FRIENDS or NONE). Counted in
 * engagement_friend_answers_total by action and result: ok, already_handled or limit.
 *
 * <p>ENG-05 (CUSTOMER only), the Friends page: ListFriends (newest friendship first, searchable) and
 * ListFriendRequests (RECEIVED or SENT, newest first; unset is FIELD_INVALID direction, D222 a), by the rules of
 * {@link FriendLists}; RemoveFriend (NONE, also when not friends; someone user_copy lacks NOT_FOUND).
 *
 * <p>The friends' calls (send, the answers and the remove) count a PostgreSQL deadlock (SQLSTATE 40P01) in
 * engagement_db_deadlocks_total, expected to stay 0, and answer SERVICE_UNAVAILABLE: try again (D215 a).
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class EngagementGrpcService extends EngagementServiceGrpc.EngagementServiceImplBase {

    static final String REQUESTS_METRIC = "engagement.friend.requests";
    static final String FIND_PEOPLE_METRIC = "engagement.find.people";
    static final String ANSWERS_METRIC = "engagement.friend.answers";
    static final String DEADLOCKS_METRIC = "engagement.db.deadlocks";
    private static final String DEADLOCK = "40P01";

    private final FriendRequests friends;
    private final FriendAnswers answers;
    private final FriendLists lists;
    private final PeopleSearch people;
    private final MeterRegistry meters;

    public EngagementGrpcService(FriendRequests friends, FriendAnswers answers, FriendLists lists, PeopleSearch people,
            MeterRegistry meters) {
        this.friends = friends;
        this.answers = answers;
        this.lists = lists;
        this.people = people;
        this.meters = meters;
    }

    @Override
    public void listFriends(SearchPageRequest request, StreamObserver<FriendPage> reply) {
        UUID me = Callers.customerId();
        PageRequest page = request.getPage();
        FriendLists.Page found = lists.friends(me, request.getSearch(), page.getFirst(), page.getAfter());
        FriendPage.Builder answer = FriendPage.newBuilder().setPageInfo(info(found));
        found.items().forEach(item -> answer.addItems(FriendEntry.newBuilder().setPerson(card(item.person()))
                .setFriendsSince(timestamp(item.at()))));
        reply.onNext(answer.build());
        reply.onCompleted();
    }

    @Override
    public void listFriendRequests(FriendRequestsRequest request, StreamObserver<FriendRequestPage> reply) {
        UUID me = Callers.customerId();
        RequestDirection direction = request.getDirection();
        if (direction != RequestDirection.RECEIVED && direction != RequestDirection.SENT) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "direction");
        }
        PageRequest page = request.getPage();
        FriendLists.Page found = lists.requests(me, direction == RequestDirection.RECEIVED, page.getFirst(),
                page.getAfter());
        FriendRequestPage.Builder answer = FriendRequestPage.newBuilder().setPageInfo(info(found));
        found.items().forEach(item -> answer.addItems(FriendRequest.newBuilder().setPerson(card(item.person()))
                .setDirection(direction).setCreatedAt(timestamp(item.at()))));
        reply.onNext(answer.build());
        reply.onCompleted();
    }

    @Override
    public void removeFriend(IdRequest request, StreamObserver<RelationState> reply) {
        UUID me = Callers.customerId();
        UUID person = id(request.getId());
        Answer answer = noDeadlock(() -> answers.remove(me, person));
        reply.onNext(RelationState.newBuilder().setPerson(card(answer.person())).setRelation(answer.relation())
                .build());
        reply.onCompleted();
    }

    private static PageInfo info(FriendLists.Page page) {
        return PageInfo.newBuilder().setEndCursor(page.endCursor()).setHasNextPage(page.hasNextPage()).build();
    }

    private static Timestamp timestamp(Instant at) {
        return Timestamp.newBuilder().setSeconds(at.getEpochSecond()).setNanos(at.getNano()).build();
    }

    @Override
    public void acceptFriendRequest(IdRequest request, StreamObserver<RelationState> reply) {
        answer(Action.ACCEPT, request, reply);
    }

    @Override
    public void declineFriendRequest(IdRequest request, StreamObserver<RelationState> reply) {
        answer(Action.DECLINE, request, reply);
    }

    @Override
    public void cancelFriendRequest(IdRequest request, StreamObserver<RelationState> reply) {
        answer(Action.CANCEL, request, reply);
    }

    private void answer(Action action, IdRequest request, StreamObserver<RelationState> reply) {
        UUID me = Callers.customerId();
        UUID person = id(request.getId());
        String name = action.name().toLowerCase(Locale.ROOT);
        Answer answer;
        try {
            answer = noDeadlock(() -> answers.answer(action, me, person));
        } catch (SpartaException e) {
            if (e.code() == ErrorCode.ALREADY_HANDLED) {
                meters.counter(ANSWERS_METRIC, "action", name, "result", "already_handled").increment();
            } else if (e.code() == ErrorCode.FRIEND_LIMIT) {
                meters.counter(ANSWERS_METRIC, "action", name, "result", "limit").increment();
            }
            throw e;
        }
        meters.counter(ANSWERS_METRIC, "action", name, "result", "ok").increment();
        reply.onNext(RelationState.newBuilder().setPerson(card(answer.person())).setRelation(answer.relation())
                .build());
        reply.onCompleted();
    }

    /** The call, with a deadlock counted and answered SERVICE_UNAVAILABLE (D215 a). */
    private <T> T noDeadlock(Supplier<T> call) {
        try {
            return call.get();
        } catch (RuntimeException e) {
            if (deadlock(e)) {
                meters.counter(DEADLOCKS_METRIC).increment();
                throw new SpartaException(ErrorCode.SERVICE_UNAVAILABLE, null, Map.of(), e);
            }
            throw e;
        }
    }

    /** Whether PostgreSQL chose this transaction as a deadlock's victim (SQLSTATE 40P01), at any depth. */
    static boolean deadlock(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && DEADLOCK.equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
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
            sent = noDeadlock(() -> friends.send(me, person));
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
