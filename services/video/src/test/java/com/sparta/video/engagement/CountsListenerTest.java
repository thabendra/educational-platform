package com.sparta.video.engagement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.sparta.contracts.events.EngagementCounts;
import com.sparta.contracts.events.EngagementCounts.ItemType;
import com.sparta.contracts.events.Envelope;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** The listener's own rules (VID-19): the version + 1, a negative total refused, an unknown item type skipped. */
class CountsListenerTest {

    /** Keeps what the listener writes, without a database. */
    static final class Recorded extends CountsStore {
        final List<long[]> likes = new ArrayList<>();

        Recorded() {
            super(null, new SimpleMeterRegistry());
        }

        @Override
        public boolean likes(UUID videoId, long count, long version) {
            likes.add(new long[] {count, version});
            return true;
        }
    }

    final Recorded store = new Recorded();
    final CountsListener listener = new CountsListener(store, null);

    static Envelope<EngagementCounts> counts(ItemType type, long likes, long subscribers, long version) {
        UUID item = UUID.randomUUID();
        return new Envelope<>(UUID.randomUUID(), "engagement.counts", 1, Instant.now(), item, version, null,
                new EngagementCounts(type, item, likes, subscribers));
    }

    @Test
    void aVideosTotal_isWrittenWithEngagementsVersionPlusOne() {
        listener.onCounts(counts(ItemType.VIDEO, 7, 0, 3));
        listener.onCounts(counts(ItemType.VIDEO, 0, 0, 0));   // a counter never changed: version 0 works
        assertThat(store.likes).extracting(l -> l[0]).containsExactly(7L, 0L);
        assertThat(store.likes).extracting(l -> l[1]).containsExactly(4L, 1L);
    }

    @Test
    void aNegativeTotal_isRefused_soTheMessageEndsInTheDlq() {
        assertThatThrownBy(() -> listener.onCounts(counts(ItemType.VIDEO, -1, 0, 3)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("likes is negative");
        assertThatThrownBy(() -> listener.onCounts(counts(ItemType.CHANNEL, 0, -2, 3)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("subscribers is negative");
        assertThat(store.likes).isEmpty();
    }

    @Test
    void anItemTypeAddedLater_isSkipped() {
        listener.onCounts(counts(ItemType.UNKNOWN, 5, 5, 3));
        assertThat(store.likes).isEmpty();
    }
}
