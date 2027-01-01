package com.sparta.engagement.likes;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.sparta.engagement.likes.LikeStore.State;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

/**
 * Like and unlike (ENG-09, §5.13 Flow 15, FR-WT-13, FR-LK-02, FR-LK-05): set a state, never toggle. The row, the
 * video's counter and its dirty mark change in one transaction, and only when the row really changed.
 *
 * <ul>
 *   <li>Like: only an AVAILABLE video (its copy row FOR SHARE); missing or DELETED is VIDEO_UNAVAILABLE, nothing
 *       written (NFR-DI-08). Within engagement.likes.undo-sec (10) of an unlike it is an Undo: liked_at kept, the
 *       video back in its place in the Liked list; later, a fresh like at the top. Already liked: a repeat.</li>
 *   <li>Unlike: a soft delete, for any video id (no copy check, never VIDEO_UNAVAILABLE); not liked is a repeat.</li>
 * </ul>
 * No call says who liked a video, only the count (FR-LK-07).
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class Likes {

    /** What a call did: a new or fresh change, an Undo, or nothing (a repeat). */
    public enum Outcome { CHANGED, UNDO, REPEAT }

    /** The state after the call and what it did. */
    public record Result(State state, Outcome outcome) {
    }

    private final LikeStore store;
    private final int undoSec;

    public Likes(LikeStore store, LikeSettings settings) {
        this.store = store;
        this.undoSec = settings.undoSec();
    }

    @Transactional
    public Result like(UUID me, UUID videoId) {
        if (!store.lockAvailable(videoId)) {
            throw new SpartaException(ErrorCode.VIDEO_UNAVAILABLE);
        }
        Optional<Boolean> fresh = store.like(me, videoId, undoSec);
        if (fresh.isEmpty()) {
            return new Result(new State(videoId, true, store.count(videoId)), Outcome.REPEAT);
        }
        return new Result(new State(videoId, true, store.counterUp(videoId)),
                Boolean.TRUE.equals(fresh.get()) ? Outcome.CHANGED : Outcome.UNDO);
    }

    @Transactional
    public Result unlike(UUID me, UUID videoId) {
        if (!store.unlike(me, videoId)) {
            return new Result(new State(videoId, false, store.count(videoId)), Outcome.REPEAT);
        }
        return new Result(new State(videoId, false, store.counterDown(videoId)), Outcome.CHANGED);
    }

    /** The states for the viewer, one per id in its order; viewer null for a caller who is not a customer. */
    @Transactional(readOnly = true)
    public List<State> states(UUID viewer, List<UUID> videoIds) {
        return videoIds.isEmpty() ? List.of() : store.states(viewer, videoIds);
    }
}
