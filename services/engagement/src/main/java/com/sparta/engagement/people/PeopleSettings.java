package com.sparta.engagement.people;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Find people's settings (ENG-02, FR-FR-02), defaults in contracts/config/config-catalogue.yaml.
 *
 * @param minChars   the shortest text, after the trim (engagement.find-people.min-chars, 3)
 * @param maxChars   the longest text (engagement.find-people.max-chars, 50)
 * @param maxResults the most people one search gives (engagement.find-people.max-results, 20)
 */
@ConfigurationProperties("sparta.engagement.find-people")
public record PeopleSettings(Integer minChars, Integer maxChars, Integer maxResults) {

    /** The most results a search may be set to give: there is no paging. */
    public static final int MAX_RESULTS = 100;

    public PeopleSettings {
        if (minChars == null || minChars < 1) {
            throw new IllegalArgumentException("sparta.engagement.find-people.min-chars must be at least 1");
        }
        if (maxChars == null || maxChars < minChars) {
            throw new IllegalArgumentException("sparta.engagement.find-people.max-chars must be at least min-chars");
        }
        if (maxResults == null || maxResults < 1 || maxResults > MAX_RESULTS) {
            throw new IllegalArgumentException("sparta.engagement.find-people.max-results must be 1 to " + MAX_RESULTS);
        }
    }
}
