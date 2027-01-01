package com.sparta.video.home;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.sparta.platform.conventions.CursorCodec;
import com.sparta.platform.conventions.PageArgs;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.video.home.FeedStore.After;
import com.sparta.video.home.ChannelStore.ChannelRow;
import com.sparta.video.home.FeedStore.Card;
import com.sparta.video.home.SubscriptionFeed.Section;
import com.sparta.video.myvideos.ListSettings;
import com.sparta.video.vendor.VendorSignals;

import io.grpc.Context;
import io.micrometer.core.instrument.MeterRegistry;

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
 *
 * <p>VID-14: home is From your subscriptions and Latest's first page, built in parallel (a virtual thread with the
 * call's gRPC context: caller and deadline). The section never fails home (CR-05); one that isn't there in
 * {@link #SUBSCRIPTIONS_WAIT} is hidden too. See all pages the same videos by a signed (publishedAt, id) cursor, not
 * tied to the channel list (D168 a); Engagement failing there is SERVICE_UNAVAILABLE.
 *
 * <p>VID-15, search and channels (D169–D171 a): the text is trimmed and compared without capitals; Search needs 1 to
 * 100 characters, suggestions give nothing for an empty text. Page 1 of a search also has up to
 * video.search.channels-max channels. A search cursor is tied to its text, a channel cursor to its channel. A channel
 * that is unknown, removed, not yet active or no id is NOT_FOUND. The search text is never logged. Metric
 * {@code video_search_total{kind=suggestions|search}}.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class HomeService implements AutoCloseable {

    static final int IDS_MAX = 100;
    static final int TEXT_MAX = 100;
    static final String SEARCH_METRIC = "video.search";
    /** Engagement's 1 s deadline and the query, within GraphQL's 2 s for home. */
    static final Duration SUBSCRIPTIONS_WAIT = Duration.ofMillis(1500);
    private static final String LATEST = "latest";
    private static final String SUBSCRIPTIONS_LIST = "subscriptions";

    /** Home: the subscriptions section (empty: hidden) and Latest's first page. */
    public record Home(Section subscriptions, LatestPage latest) {
    }

    /** A search's page: the matching channels (page 1 only) and the matching videos. */
    public record Results(List<ChannelRow> channels, LatestPage videos) {
    }

    private final FeedStore store;
    private final FeedCache feed;
    private final CursorCodec cursors;
    private final FeedSettings settings;
    private final SubscriptionFeed subscriptions;
    private final ChannelStore channels;
    private final ListSettings.Search search;
    private final MeterRegistry meters;
    private final ExecutorService parts = Executors.newVirtualThreadPerTaskExecutor();

    public HomeService(FeedStore store, FeedCache feed, CursorCodec cursors, FeedSettings settings,
            SubscriptionFeed subscriptions, ChannelStore channels, ListSettings lists, MeterRegistry meters) {
        this.store = store;
        this.feed = feed;
        this.cursors = cursors;
        this.settings = settings;
        this.subscriptions = subscriptions;
        this.channels = channels;
        this.search = lists.search();
        this.meters = meters;
    }

    /** Up to video.search.suggestions-max titles; an empty text has none. */
    public List<String> suggestions(String text) {
        String clean = text == null ? "" : text.strip();
        if (clean.length() > TEXT_MAX) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "text");
        }
        searched("suggestions");
        if (clean.isEmpty()) {
            return List.of();
        }
        String lower = clean.toLowerCase(Locale.ROOT);
        return store.suggestions(FeedStore.like(lower), lower, search.suggestionsMax());
    }

    public Results search(String text, int first, String after) {
        String clean = text == null ? "" : text.strip();
        if (clean.isEmpty() || clean.length() > TEXT_MAX) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "text");
        }
        String lower = clean.toLowerCase(Locale.ROOT);
        String like = FeedStore.like(lower);
        PageArgs.CursorPage page = page(first, after);
        String list = "search:" + lower;
        After from = page.after() == null ? null : after(page.after(), list);
        LatestPage videos = build((a, limit) -> store.search(like, a, limit), from, page, list);
        searched("search");
        return new Results(from == null ? channels.search(like, lower, search.channelsMax()) : List.of(), videos);
    }

    public ChannelRow channel(String id) {
        return channels.channel(channelId(id)).orElseThrow(() -> new SpartaException(ErrorCode.NOT_FOUND));
    }

    public LatestPage channelVideos(String id, int first, String after) {
        UUID channel = channel(id).id();
        PageArgs.CursorPage page = page(first, after);
        String list = "channel:" + channel;
        After from = page.after() == null ? null : after(page.after(), list);
        return build((a, limit) -> store.ofChannels(List.of(channel), a, limit), from, page, list);
    }

    /** My subscriptions' cards: at most 100 ids (else FIELD_INVALID ids), in the order asked, others left out. */
    public List<ChannelRow> channels(List<String> ids) {
        if (ids.size() > IDS_MAX) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "ids");
        }
        return channels.byIds(uuids(ids));
    }

    private void searched(String kind) {
        meters.counter(SEARCH_METRIC, "kind", kind).increment();
    }

    private static UUID channelId(String id) {
        try {
            return UUID.fromString(id == null ? "" : id.strip());
        } catch (IllegalArgumentException e) {
            throw new SpartaException(ErrorCode.NOT_FOUND);   // no id is no channel (D171 a)
        }
    }

    private static List<UUID> uuids(List<String> ids) {
        List<UUID> wanted = new ArrayList<>();
        for (String id : ids) {
            try {
                wanted.add(UUID.fromString(id.strip()));
            } catch (IllegalArgumentException e) {
                // not an id: left out like a missing one
            }
        }
        return wanted;
    }

    public LatestPage latest(int first, String after) {
        PageArgs.CursorPage page = page(first, after);
        BiFunction<After, Integer, List<Card>> rows = store::latest;
        if (page.after() != null) {
            return build(rows, after(page.after(), LATEST), page, LATEST);
        }
        return page.first() == settings.home().pageSize()
                ? feed.firstPage(() -> build(rows, null, page, LATEST)) : build(rows, null, page, LATEST);
    }

    /** Home for {@code customer}: both parts at once; {@code first} sizes Latest. */
    public Home home(UUID customer, int first) {
        page(first, "");
        int max = settings.home().subscriptionsMax();
        Future<Section> section = parts.submit(Context.current().wrap(() -> subscriptions.section(customer, max)));
        LatestPage latest;
        try {
            latest = latest(first, "");
        } catch (RuntimeException e) {
            section.cancel(true);
            throw e;
        }
        try {
            return new Home(section.get(SUBSCRIPTIONS_WAIT.toMillis(), TimeUnit.MILLISECONDS), latest);
        } catch (TimeoutException | ExecutionException e) {
            section.cancel(true);
            return new Home(subscriptions.hidden(e), latest);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Home(subscriptions.hidden(e), latest);
        }
    }

    /** See all: the subscribed channels' videos, a page at a time. */
    public LatestPage subscriptionPage(UUID customer, int first, String after) {
        PageArgs.CursorPage page = page(first, after);
        After from = page.after() == null ? null : after(page.after(), SUBSCRIPTIONS_LIST);
        List<UUID> channels = subscriptions.channels(customer);
        return build((a, limit) -> store.ofChannels(channels, a, limit), from, page, SUBSCRIPTIONS_LIST);
    }

    /** first 0 is video.home.page-size, 1 to 24 kept, anything else FIELD_INVALID first (D165 a, D168 a). */
    private PageArgs.CursorPage page(int first, String after) {
        if (first < 0 || first > FeedSettings.MAX_FIRST) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "first");
        }
        return PageArgs.cursor(first == 0 ? null : first, after, settings.home().pageSize(), FeedSettings.MAX_FIRST);
    }

    public List<Card> cards(List<String> ids) {
        if (ids.size() > IDS_MAX) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "ids");
        }
        return store.cards(uuids(ids));
    }

    /** After the copy's commit: the cached first page shows the channel's old name no longer. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    void onRenamed(VendorSignals.Renamed signal) {
        feed.evict();
    }

    private LatestPage build(BiFunction<After, Integer, List<Card>> query, After after, PageArgs.CursorPage page,
            String list) {
        List<Card> rows = query.apply(after, page.fetchSize());
        boolean more = rows.size() > page.first();
        List<Card> shown = more ? rows.subList(0, page.first()) : rows;
        String end = shown.isEmpty() ? "" : cursors.encode(List.of(String.valueOf(shown.getLast().publishedAt())),
                shown.getLast().id().toString(), CursorCodec.filterHash(list));
        return new LatestPage(shown, end, more, Instant.now());
    }

    private After after(String cursor, String list) {
        CursorCodec.Position position = cursors.decode(cursor, CursorCodec.filterHash(list));
        try {
            return new After(Instant.parse(position.sortValues().getFirst()), UUID.fromString(position.lastId()));
        } catch (DateTimeParseException | IllegalArgumentException | NoSuchElementException e) {
            throw new SpartaException(ErrorCode.INVALID_CURSOR, "after");   // signed, but not one of this list
        }
    }

    @Override
    public void close() {
        parts.shutdownNow();
    }
}
