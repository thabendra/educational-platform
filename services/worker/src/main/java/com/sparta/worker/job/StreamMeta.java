package com.sparta.worker.job;

import java.util.List;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code streams/{videoId}/meta.json}, half of the done marker (WRK-01): what the DONE result tells Video (WRK-06).
 * WRK-03 writes it with {@link #json()} after the renditions; {@link #read} reads it back, also on a try again that
 * finds the marker. Its fields are the DONE fields of processing.result (events.yaml):
 *
 * <pre>
 * {"qualities":[1080,720,480,360,240],"durationSec":3600,"width":1920,"height":1080,
 *  "hlsManifestKey":"streams/{id}/master.m3u8","dashManifestKey":"streams/{id}/manifest.mpd",
 *  "thumbnailKey":"thumbnails/{id}/1.jpg"}
 * </pre>
 *
 * A field it doesn't know is ignored; a missing or wrong one makes it unreadable, an error like any other (the try
 * fails, FAILED after the last one).
 *
 * @param qualities       the renditions' heights, highest first
 * @param durationSec     the video's length in whole seconds
 * @param width           the source's width (upright)
 * @param height          the source's height (upright)
 * @param hlsManifestKey  the HLS master playlist's key in sparta-media
 * @param dashManifestKey the DASH manifest's key in sparta-media
 * @param thumbnailKey    the card image's key in sparta-media (WRK-04)
 */
public record StreamMeta(List<Integer> qualities, Integer durationSec, Integer width, Integer height,
        String hlsManifestKey, String dashManifestKey, String thumbnailKey) {

    private static final JsonMapper JSON = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    public StreamMeta {
        if (qualities == null || qualities.isEmpty()
                || qualities.stream().anyMatch(quality -> quality == null || quality < 1)) {
            throw new IllegalArgumentException("meta.json needs qualities, each a positive height");
        }
        positive("width", width);
        positive("height", height);
        if (durationSec == null || durationSec < 0) {
            throw new IllegalArgumentException("meta.json needs durationSec, 0 or more");
        }
        present("hlsManifestKey", hlsManifestKey);
        present("dashManifestKey", dashManifestKey);
        present("thumbnailKey", thumbnailKey);
        qualities = List.copyOf(qualities);
    }

    /**
     * @throws IllegalStateException when the text is not a usable meta.json (the message names the problem, never the
     *                               text)
     */
    public static StreamMeta read(String json) {
        StreamMeta meta;
        try {
            meta = JSON.readValue(json, StreamMeta.class);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(e.getMessage(), e);
        } catch (JacksonException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IllegalArgumentException wrong) {   // the constructor's check, wrapped by Jackson
                throw new IllegalStateException(wrong.getMessage(), e);
            }
            throw new IllegalStateException("meta.json is not valid JSON of its fields (" + e.getClass()
                    .getSimpleName() + ")", e);
        }
        if (meta == null) {
            throw new IllegalStateException("meta.json is empty");
        }
        return meta;
    }

    /** The text of meta.json. */
    public String json() {
        return JSON.writeValueAsString(this);
    }

    private static void positive(String name, Integer value) {
        if (value == null || value < 1) {
            throw new IllegalArgumentException("meta.json needs " + name + ", a positive number");
        }
    }

    private static void present(String name, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("meta.json needs " + name);
        }
    }
}
