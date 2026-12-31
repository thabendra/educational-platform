package com.sparta.video.history;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.sparta.platform.conventions.CursorCodec;
import com.sparta.platform.conventions.PageArgs;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.video.history.HistoryStore.After;
import com.sparta.video.history.HistoryStore.Entry;
import com.sparta.video.history.HistoryStore.Resume;
import com.sparta.video.history.HistoryStore.Save;
import com.sparta.video.watch.StreamViewers;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Resume positions and the History list of a customer (VID-11, FR-RS-01 to FR-RS-08, FR-HI-01 to FR-HI-08, CR-20).
 * The caller's id comes checked (CUSTOMER only); this checks the input (D159 a):
 *
 * <ul>
 *   <li>A save: the video must be AVAILABLE (else VIDEO_UNAVAILABLE, nothing saved), positionSec 0 to its duration
 *       and playedSec 0 or more (else FIELD_INVALID position_sec / played_sec). The played time grows by at most the
 *       time since stream_start (VID-10) and the last save; no stream_start, or Redis down: it doesn't grow.</li>
 *   <li>The list: first 0 is 15, more is capped at 15; the cursor is signed (CON-04) and made for its search and
 *       continueWatching, so another filter's cursor is INVALID_CURSOR. The search is trimmed, at most 100
 *       characters, and never logged.</li>
 * </ul>
 *
 * <p>Metric {@code video_position_saves_total}.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class HistoryService {

    static final int SEARCH_MAX = 100;
    static final String METRIC = "video.position.saves";

    /** One page: its entries, and the cursor of its last one when more follow. */
    public record Page(List<Entry> entries, String endCursor, boolean hasNextPage) {
    }

    private final HistoryStore store;
    private final AvailableVideos available;
    private final StreamViewers viewers;
    private final CursorCodec cursors;
    private final HistorySettings settings;
    private final Counter saves;

    public HistoryService(HistoryStore store, AvailableVideos available, StreamViewers viewers, CursorCodec cursors,
            HistorySettings settings, MeterRegistry meters) {
        this.store = store;
        this.available = available;
        this.viewers = viewers;
        this.cursors = cursors;
        this.settings = settings;
        this.saves = Counter.builder(METRIC).description("Resume positions saved (VID-11)").register(meters);
    }

    public void save(UUID customer, String videoId, int positionSec, int playedSec, boolean ended) {
        UUID video = id(videoId, "video_id");
        int duration = available.duration(video).orElseThrow(() -> new SpartaException(ErrorCode.VIDEO_UNAVAILABLE));
        if (positionSec < 0 || positionSec > duration) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "position_sec");
        }
        if (playedSec < 0) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "played_sec");
        }
        Instant start = viewers.startOf(customer, video);
        store.save(new Save(customer, video, positionSec, playedSec, ended, start), retention());
        saves.increment();
    }

    /** The resume point and played time GetWatchVideo shows a customer (FR-RS-05, CR-20). */
    public Resume resume(UUID customer, UUID videoId) {
        return store.resume(customer, videoId, retention());
    }

    public Page list(UUID customer, String search, boolean continueWatching, int first, String after) {
        String text = search(search);
        int size = settings.history().pageSize();
        PageArgs.CursorPage page = PageArgs.cursor(first == 0 ? null : first, after, size, size);
        String filter = CursorCodec.filterHash(text, continueWatching);
        After from = page.after() == null ? null : after(page.after(), filter);
        List<Entry> rows = store.page(customer, text, continueWatching, from, page.fetchSize(), retention());
        boolean more = rows.size() > page.first();
        List<Entry> shown = more ? rows.subList(0, page.first()) : rows;
        String end = shown.isEmpty() ? "" : cursors.encode(List.of(shown.getLast().lastWatchedAt().toString()),
                shown.getLast().videoId().toString(), filter);
        return new Page(shown, end, more);
    }

    public int remove(UUID customer, String videoId) {
        return store.remove(customer, id(videoId, "id"));
    }

    public int clear(UUID customer) {
        return store.clear(customer);
    }

    private int retention() {
        return settings.watch().resumeRetentionDays();
    }

    private After after(String cursor, String filter) {
        CursorCodec.Position position = cursors.decode(cursor, filter);
        try {
            return new After(Instant.parse(position.sortValues().getFirst()), UUID.fromString(position.lastId()));
        } catch (DateTimeParseException | IllegalArgumentException | java.util.NoSuchElementException e) {
            throw new SpartaException(ErrorCode.INVALID_CURSOR, "after");   // signed, but not one of this list
        }
    }

    static String search(String value) {
        String text = value == null ? "" : value.strip();
        if (text.length() > SEARCH_MAX) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "search");
        }
        return text.isEmpty() ? null : text;
    }

    private static UUID id(String value, String field) {
        try {
            return UUID.fromString(value == null ? "" : value.strip());
        } catch (IllegalArgumentException e) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, field);
        }
    }
}
