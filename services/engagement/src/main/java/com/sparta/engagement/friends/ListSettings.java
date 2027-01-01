package com.sparta.engagement.friends;

import org.springframework.boot.context.properties.ConfigurationProperties;

import com.sparta.platform.conventions.PageArgs;

/**
 * The lists' page sizes (ENG-05, CON-04), defaults in contracts/config/config-catalogue.yaml.
 *
 * @param pageSize    items of a page when the call asks for none (engagement.list.page-size, 20)
 * @param maxPageSize the most items a page may ask for; more is FIELD_INVALID first (engagement.list.max-page-size,
 *                    50, D218 a)
 */
@ConfigurationProperties("sparta.engagement.list")
public record ListSettings(Integer pageSize, Integer maxPageSize) {

    public ListSettings {
        if (maxPageSize == null || maxPageSize < 1 || maxPageSize > PageArgs.MAX_FIRST) {
            throw new IllegalArgumentException("sparta.engagement.list.max-page-size must be 1 to "
                    + PageArgs.MAX_FIRST);
        }
        if (pageSize == null || pageSize < 1 || pageSize > maxPageSize) {
            throw new IllegalArgumentException("sparta.engagement.list.page-size must be 1 to max-page-size");
        }
    }
}
