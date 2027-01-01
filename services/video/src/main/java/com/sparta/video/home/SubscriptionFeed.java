package com.sparta.video.home;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.sparta.contracts.engagement.v1.SubscribedChannelsResponse;
import com.sparta.contracts.engagement.v1.SubscriptionLookupServiceGrpc;
import com.sparta.contracts.engagement.v1.UserRequest;
import com.sparta.platform.grpc.client.GrpcClients;
import com.sparta.video.home.FeedStore.Card;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * From your subscriptions (VID-14, FR-HF-02, CR-05): the customer's channels from Engagement
 * (SubscriptionLookupService/GetSubscribedChannels; caller video's policy: 1 s, no retry, breaker, FAIL_OPEN, D166 a),
 * then their newest AVAILABLE videos.
 *
 * <p>On home the section never fails the call (D167 a): Engagement down, slow or refused by the breaker, a bad answer,
 * or the query failing all give an empty, hidden section, a WARN {@code home.subscriptions_unavailable} at most once a
 * minute per pod and {@code video_home_subscriptions_total{result=hidden_error}}. See all instead gets
 * SERVICE_UNAVAILABLE from {@link #channels}. The channel ids are private: never logged.
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class SubscriptionFeed {

    static final String METRIC = "video.home.subscriptions";
    /** FR-SB-06: a customer follows at most 1,000 channels. */
    static final int CHANNELS_MAX = 1000;
    static final Duration WARN_EVERY = Duration.ofMinutes(1);
    private static final Logger log = LoggerFactory.getLogger(SubscriptionFeed.class);

    /** The section's cards, and whether See all has more; no cards: the section is hidden. */
    public record Section(List<Card> cards, boolean hasMore) {
        public static final Section HIDDEN = new Section(List.of(), false);

        public Section {
            cards = List.copyOf(cards);
        }
    }

    private final SubscriptionLookupServiceGrpc.SubscriptionLookupServiceBlockingStub engagement;
    private final FeedStore store;
    private final MeterRegistry meters;
    private final AtomicLong lastWarn = new AtomicLong(System.nanoTime() - WARN_EVERY.toNanos());

    public SubscriptionFeed(GrpcClients clients, FeedStore store, MeterRegistry meters) {
        this.engagement = clients.get(SubscriptionLookupServiceGrpc.SubscriptionLookupServiceBlockingStub.class);
        this.store = store;
        this.meters = meters;
    }

    /**
     * The customer's channels: at most 1,000, each once, ids that are no UUID left out (D168 a). Engagement failing
     * is SERVICE_UNAVAILABLE (GrpcClients.call).
     */
    public List<UUID> channels(UUID customer) {
        SubscribedChannelsResponse reply = GrpcClients.call(() -> engagement.getSubscribedChannels(
                UserRequest.newBuilder().setUserId(customer.toString()).build()));
        Set<UUID> channels = new LinkedHashSet<>();
        for (String id : reply.getChannelIdsList()) {
            if (channels.size() == CHANNELS_MAX) {
                break;
            }
            try {
                channels.add(UUID.fromString(id));
            } catch (IllegalArgumentException e) {
                // not a channel id: left out
            }
        }
        return new ArrayList<>(channels);
    }

    /** Home's section: up to {@code max} cards; never throws. */
    public Section section(UUID customer, int max) {
        try {
            List<Card> rows = store.ofChannels(channels(customer), null, max + 1);
            boolean more = rows.size() > max;
            Section section = new Section(more ? rows.subList(0, max) : rows, more);
            count(section.cards().isEmpty() ? "empty" : "shown");
            return section;
        } catch (RuntimeException e) {
            return hidden(e);
        }
    }

    /** The section hidden after {@code failure} (also a part that took too long, from {@link HomeService}). */
    public Section hidden(Throwable failure) {
        count("hidden_error");
        long now = System.nanoTime();
        long last = lastWarn.get();
        if (now - last >= WARN_EVERY.toNanos() && lastWarn.compareAndSet(last, now)) {
            Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            log.atWarn().addKeyValue("event", "home.subscriptions_unavailable")
                    .addKeyValue("error", cause.getClass().getSimpleName()).log("home.subscriptions_unavailable");
        }
        return Section.HIDDEN;
    }

    private void count(String result) {
        meters.counter(METRIC, "result", result).increment();
    }
}
