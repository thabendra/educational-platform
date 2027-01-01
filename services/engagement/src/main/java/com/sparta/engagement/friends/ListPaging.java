package com.sparta.engagement.friends;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.sparta.platform.conventions.CursorCodec;
import com.sparta.platform.conventions.PageArgs;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

/**
 * The rules Engagement's lists share (ENG-05 Friends page, ENG-07 My subscriptions, ENG-10 Liked), newest first by
 * (time, id):
 *
 * <ul>
 *   <li>The search: trimmed, one space between words, 1 to 50 characters as a person sees them, empty means none
 *       (D220 a, D228 a); matched partially with LIKE … ESCAPE '\', wildcards as themselves. Never logged.</li>
 *   <li>Paging: first 0 is engagement.list.page-size (20), more than engagement.list.max-page-size (50) is
 *       FIELD_INVALID first (D218 a); a signed cursor of the last row's (time, id) made for the list and its filter,
 *       so an edited one or another filter's is INVALID_CURSOR (CON-04).</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class ListPaging {

    /** The longest search text (FR-FR-06, FR-SB-01). */
    static final int SEARCH_MAX_CHARS = 50;

    /** Where a page starts: nulls for the first page. */
    public record Position(OffsetDateTime at, UUID id) {
    }

    private final CursorCodec cursors;
    private final ListSettings settings;

    public ListPaging(CursorCodec cursors, ListSettings settings) {
        this.cursors = cursors;
        this.settings = settings;
    }

    /** The search as filtered; null when there is none. */
    public static String search(String search) {
        String text = search == null ? "" : search.strip().replaceAll("\\s+", " ");
        if (text.isEmpty()) {
            return null;
        }
        if (text.codePointCount(0, text.length()) > SEARCH_MAX_CHARS) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "search");
        }
        return text;
    }

    /** The LIKE pattern of a search (null stays null): %, _ and the escape \ itself matched as themselves. */
    public static String pattern(String text) {
        return text == null ? null : "%" + escape(text) + "%";
    }

    static String escape(String text) {
        return text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /** The page asked for; {@code first} 0 is engagement.list.page-size, {@code after} "" the start. */
    public PageArgs.CursorPage page(int first, String after) {
        return page(first, after, settings.pageSize());
    }

    /**
     * The page asked for, with a list's own default page ({@code first} 0), such as the Liked list's 12 (ENG-10,
     * D239 a); the most is engagement.list.max-page-size for every list.
     */
    public PageArgs.CursorPage page(int first, String after, int defaultSize) {
        if (first > settings.maxPageSize()) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "first");   // not capped (D218 a)
        }
        return PageArgs.cursor(first == 0 ? null : first, after == null || after.isEmpty() ? null : after,
                defaultSize, settings.maxPageSize());
    }

    /** Where the page after {@code cursor} starts, for this list's filter. */
    public Position position(String cursor, String filter) {
        if (cursor == null) {
            return new Position(null, null);
        }
        CursorCodec.Position position = cursors.decode(cursor, filter);
        try {
            return new Position(Instant.parse(position.sortValues().getFirst()).atOffset(ZoneOffset.UTC),
                    UUID.fromString(position.lastId()));
        } catch (DateTimeParseException | IllegalArgumentException | NoSuchElementException e) {
            throw new SpartaException(ErrorCode.INVALID_CURSOR, "after");   // signed, but not one of these lists
        }
    }

    /** The cursor after the row at ({@code at}, {@code id}). */
    public String cursor(Instant at, UUID id, String filter) {
        return cursors.encode(List.of(at.toString()), id.toString(), filter);
    }
}
