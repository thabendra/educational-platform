package com.sparta.video.home;

import java.time.Instant;
import java.util.List;

import com.sparta.video.home.FeedStore.Card;

import tools.jackson.databind.json.JsonMapper;

/**
 * The first Latest page as Video Redis keeps it at feed:latest:p1 (VID-13, D164 a): the finished page, its signed
 * cursor included, so a cache hit needs no query and no signing.
 */
public record LatestPage(List<Card> items, String endCursor, boolean hasNextPage, Instant builtAt) {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    public LatestPage {
        items = List.copyOf(items);
    }

    public String toJson() {
        return JSON.writeValueAsString(this);
    }

    /** The page, or a JacksonException for a value that is no page. */
    public static LatestPage fromJson(String json) {
        return JSON.readValue(json, LatestPage.class);
    }
}
