package com.sparta.engagement.friends;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.sparta.engagement.friends.FriendAnswers.Action;
import com.sparta.engagement.friends.FriendAnswers.Step;
import com.sparta.engagement.friends.FriendStore.Pair;

/** The answer state table (ENG-04, §5.14, FR-NT-05): what accept, decline and cancel do with the pair's row. */
class FriendAnswerStateTest {

    static final UUID ME = UUID.fromString("00000000-0000-7000-8000-000000000001");
    static final UUID THEM = UUID.fromString("00000000-0000-7000-8000-000000000002");

    static Optional<Pair> row(UUID requester, String status) {
        return Optional.of(new Pair(UUID.randomUUID(), requester, status, false, 0));
    }

    static Step next(Action action, Optional<Pair> row) {
        return FriendAnswers.next(action, row, ME);
    }

    @Test
    void accept() {
        assertThat(next(Action.ACCEPT, row(THEM, "PENDING"))).isEqualTo(Step.ACCEPT);
        assertThat(next(Action.ACCEPT, row(THEM, "FRIENDS"))).isEqualTo(Step.IS_FRIENDS);
        assertThat(next(Action.ACCEPT, row(ME, "FRIENDS"))).isEqualTo(Step.IS_FRIENDS);
        assertThat(next(Action.ACCEPT, row(ME, "PENDING"))).isEqualTo(Step.ALREADY_HANDLED);   // my own request
        assertThat(next(Action.ACCEPT, row(THEM, "DECLINED"))).isEqualTo(Step.ALREADY_HANDLED);
        assertThat(next(Action.ACCEPT, Optional.empty())).isEqualTo(Step.ALREADY_HANDLED);      // cancelled
    }

    @Test
    void decline() {
        assertThat(next(Action.DECLINE, row(THEM, "PENDING"))).isEqualTo(Step.DECLINE);
        assertThat(next(Action.DECLINE, row(THEM, "DECLINED"))).isEqualTo(Step.IS_DECLINED);   // declined by me
        assertThat(next(Action.DECLINE, row(ME, "DECLINED"))).isEqualTo(Step.ALREADY_HANDLED);  // they declined me
        assertThat(next(Action.DECLINE, row(ME, "PENDING"))).isEqualTo(Step.ALREADY_HANDLED);
        assertThat(next(Action.DECLINE, row(THEM, "FRIENDS"))).isEqualTo(Step.ALREADY_HANDLED);
        assertThat(next(Action.DECLINE, Optional.empty())).isEqualTo(Step.ALREADY_HANDLED);
    }

    @Test
    void cancel() {
        assertThat(next(Action.CANCEL, row(ME, "PENDING"))).isEqualTo(Step.CANCEL);
        assertThat(next(Action.CANCEL, row(THEM, "PENDING"))).isEqualTo(Step.ALREADY_HANDLED);
        assertThat(next(Action.CANCEL, row(ME, "FRIENDS"))).isEqualTo(Step.ALREADY_HANDLED);    // accepted elsewhere
        assertThat(next(Action.CANCEL, row(ME, "DECLINED"))).isEqualTo(Step.ALREADY_HANDLED);
        assertThat(next(Action.CANCEL, Optional.empty())).isEqualTo(Step.ALREADY_HANDLED);      // cancelled twice
    }
}
