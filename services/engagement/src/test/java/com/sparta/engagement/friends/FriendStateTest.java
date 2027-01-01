package com.sparta.engagement.friends;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.sparta.engagement.friends.FriendRequests.Step;
import com.sparta.engagement.friends.FriendStore.Pair;

/** The state table of step 4 (ENG-03, §5.14): what a send does with the pair's existing row. */
class FriendStateTest {

    static final UUID ME = UUID.fromString("00000000-0000-7000-8000-000000000001");
    static final UUID THEM = UUID.fromString("00000000-0000-7000-8000-000000000002");

    static Pair pair(UUID requester, String status, boolean declinedRecently) {
        return new Pair(UUID.randomUUID(), requester, status, declinedRecently, 0);
    }

    @Test
    void myPendingRequestIsARepeat() {
        assertThat(FriendRequests.next(pair(ME, "PENDING", false), ME)).isEqualTo(Step.REPEAT_SENT);
    }

    @Test
    void theirPendingRequestIsCrossedAndAccepted() {
        assertThat(FriendRequests.next(pair(THEM, "PENDING", false), ME)).isEqualTo(Step.ACCEPT);
    }

    @Test
    void friendsIsARepeatWhoeverAsked() {
        assertThat(FriendRequests.next(pair(ME, "FRIENDS", false), ME)).isEqualTo(Step.REPEAT_FRIENDS);
        assertThat(FriendRequests.next(pair(THEM, "FRIENDS", false), ME)).isEqualTo(Step.REPEAT_FRIENDS);
    }

    @Test
    void myRecentlyDeclinedRequestWaits() {
        assertThat(FriendRequests.next(pair(ME, "DECLINED", true), ME)).isEqualTo(Step.DECLINED_RECENTLY);
    }

    @Test
    void aDeclineIsReusedAfterTheWaitOrWhenIWasTheOneWhoDeclined() {
        assertThat(FriendRequests.next(pair(ME, "DECLINED", false), ME)).isEqualTo(Step.REUSE);
        assertThat(FriendRequests.next(pair(THEM, "DECLINED", true), ME)).isEqualTo(Step.REUSE);
        assertThat(FriendRequests.next(pair(THEM, "DECLINED", false), ME)).isEqualTo(Step.REUSE);
    }

    @Test
    void anUnknownStatusIsABug() {
        Pair odd = pair(ME, "BLOCKED", false);
        assertThatThrownBy(() -> FriendRequests.next(odd, ME)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void theSettingsRefuseMissingOrBadLimits() {
        assertThatThrownBy(() -> new FriendSettings(0, 50, 7)).hasMessageContaining("friends.max");
        assertThatThrownBy(() -> new FriendSettings(500, null, 7)).hasMessageContaining("pending-sent-max");
        assertThatThrownBy(() -> new FriendSettings(500, 50, -1)).hasMessageContaining("declined-wait-days");
        assertThat(new FriendSettings(500, 50, 7).declinedWaitDays()).isEqualTo(7);
    }
}
