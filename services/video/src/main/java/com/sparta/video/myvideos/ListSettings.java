package com.sparta.video.myvideos;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The vendor list's settings (VID-08), defaults in contracts/config/config-catalogue.yaml.
 *
 * @param myVideos rows per page when the call asks for none (video.my-videos.page-size, 20, CR-14)
 * @param search   titles a suggestion list holds (video.search.suggestions-max, 10, FR-VL-06, FR-HF-04) and the
 *                 channels a search shows first (video.search.channels-max, 3, VID-15)
 * @param media    the unsigned address of sparta-media (video.media.base-url, D148 a)
 * @param dashboard the most-viewed videos the vendor's dashboard shows (video.dashboard.top-videos, 5, FR-VD-03)
 * @param adminList rows per page of the Super Admin's lists when the call asks for none (video.admin-list.page-size,
 *                  20, §5.15, VID-23)
 */
@ConfigurationProperties("sparta.video")
public record ListSettings(MyVideos myVideos, Search search, Media media, Dashboard dashboard,
        AdminList adminList) {

    /** The most rows a page may ask for (OffsetPageRequest, common.proto). */
    public static final int MAX_PAGE_SIZE = 100;
    /** The dashboard's longest top list (D193 a). */
    public static final int MAX_TOP_VIDEOS = 20;

    public ListSettings {
        if (myVideos == null || search == null || media == null || dashboard == null || adminList == null) {
            throw new IllegalArgumentException(
                    "sparta.video.my-videos, search, media, dashboard and admin-list must be set");
        }
    }

    public record MyVideos(Integer pageSize) {
        public MyVideos {
            if (pageSize == null || pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
                throw new IllegalArgumentException("sparta.video.my-videos.page-size must be 1 to " + MAX_PAGE_SIZE);
            }
        }
    }

    public record Search(Integer suggestionsMax, Integer channelsMax) {
        public Search {
            if (suggestionsMax == null || suggestionsMax < 1) {
                throw new IllegalArgumentException("sparta.video.search.suggestions-max must be at least 1");
            }
            if (channelsMax == null || channelsMax < 1) {
                throw new IllegalArgumentException("sparta.video.search.channels-max must be at least 1");
            }
        }
    }

    public record AdminList(Integer pageSize) {
        public AdminList {
            if (pageSize == null || pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
                throw new IllegalArgumentException("sparta.video.admin-list.page-size must be 1 to " + MAX_PAGE_SIZE);
            }
        }
    }

    public record Dashboard(Integer topVideos) {
        public Dashboard {
            if (topVideos == null || topVideos < 1 || topVideos > MAX_TOP_VIDEOS) {
                throw new IllegalArgumentException("sparta.video.dashboard.top-videos must be 1 to " + MAX_TOP_VIDEOS);
            }
        }
    }

    public record Media(String baseUrl) {
        public Media {
            if (baseUrl == null || !(baseUrl.strip().startsWith("http://") || baseUrl.strip().startsWith("https://"))) {
                throw new IllegalArgumentException("sparta.video.media.base-url must be an http(s) address");
            }
            baseUrl = baseUrl.strip().replaceAll("/+$", "");
        }

        /** The unsigned address of a key in sparta-media; empty when there is no key. */
        public String url(String key) {
            return key == null || key.isBlank() ? "" : baseUrl + "/" + key;
        }
    }
}
