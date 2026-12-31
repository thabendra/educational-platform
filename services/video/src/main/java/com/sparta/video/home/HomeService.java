package com.sparta.video.home;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.sparta.platform.conventions.CursorCodec;
import com.sparta.platform.conventions.PageArgs;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.video.home.FeedStore.After;
import com.sparta.video.home.FeedStore.Card;
import com.sparta.video.vendor.VendorSignals;

/**
 * Latest videos and cards by ids (VID-13, FR-HF-01, FR-HF-03, FR-HF-06 to FR-HF-09). The caller comes checked
 * (CUSTOMER only); this checks the input (D165 a):
 *
 * <ul>
 *   <li>first 0 is video.home.page-size (12), 1 to 24 is kept, more is FIELD_INVALID first. Only the first page of
 *       the default size is cached ({@link FeedCache}); a later page, or another size, is one query.</li>
 *   <li>The cursor is the signed (publishedAt, id) of the last card (CON-04): a new video is newer than every card
 *       shown, so a later page never repeats or skips one. A changed cursor is INVALID_CURSOR.</li>
 *   <li>Cards by ids: at most 100 (else FIELD_INVALID ids), in the order asked; an id that is no UUID is left out like
 *       a missing one.</li>
 * </ul>
 *
 * A vendor's new name drops the cached first page after the copy's commit (publish: VID-07; delete: VID-16, VID-18).
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class HomeService {

    static final int IDS_MAX = 100;
    private static final String LATEST = "latest";

    private final FeedStore store;
    private final FeedCache feed;
    private final CursorCodec cursors;
    private final FeedSettings settings;

    public HomeService(FeedStore store, FeedCache feed, CursorCodec cursors, FeedSettings settings) {
        this.store = store;
        this.feed = feed;
        this.cursors = cursors;
        this.settings = settings;
    }

    public LatestPage latest(int first, String after) {
        if (first < 0 || first > FeedSettings.MAX_FIRST) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "first");
        }
        int size = settings.home().pageSize();
        PageArgs.CursorPage page = PageArgs.cursor(first == 0 ? null : first, after, size, FeedSettings.MAX_FIRST);
        if (page.after() != null) {
            return build(after(page.after()), page);
        }
        return page.first() == size ? feed.firstPage(() -> build(null, page)) : build(null, page);
    }

    public List<Card> cards(List<String> ids) {
        if (ids.size() > IDS_MAX) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "ids");
        }
        List<UUID> wanted = new ArrayList<>();
        for (String id : ids) {
            try {
                wanted.add(UUID.fromString(id.strip()));
            } catch (IllegalArgumentException e) {
                // not an id: left out like a missing video
            }
        }
        return store.cards(wanted);
    }

    /** After the copy's commit: the cached first page shows the channel's old name no longer. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    void onRenamed(VendorSignals.Renamed signal) {
        feed.evict();
    }

    private LatestPage build(After after, PageArgs.CursorPage page) {
        List<Card> rows = store.latest(after, page.fetchSize());
        boolean more = rows.size() > page.first();
        List<Card> shown = more ? rows.subList(0, page.first()) : rows;
        String end = shown.isEmpty() ? "" : cursors.encode(List.of(String.valueOf(shown.getLast().publishedAt())),
                shown.getLast().id().toString(), CursorCodec.filterHash(LATEST));
        return new LatestPage(shown, end, more, Instant.now());
    }

    private After after(String cursor) {
        CursorCodec.Position position = cursors.decode(cursor, CursorCodec.filterHash(LATEST));
        try {
            return new After(Instant.parse(position.sortValues().getFirst()), UUID.fromString(position.lastId()));
        } catch (DateTimeParseException | IllegalArgumentException | NoSuchElementException e) {
            throw new SpartaException(ErrorCode.INVALID_CURSOR, "after");   // signed, but not one of this list
        }
    }
}
