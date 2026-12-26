package com.sparta.platform.conventions;

import java.util.Optional;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

/**
 * The paging arguments of a list, checked the same way everywhere (CON-04).
 *
 * <ul>
 *   <li>Scrolled lists use a cursor: {@code first} (each list states its default and maximum, never above
 *       {@value #MAX_FIRST}) and {@code after}.</li>
 *   <li>Admin lists use page numbers: {@code page} from 1 and {@code pageSize} (default {@value #DEFAULT_PAGE_SIZE},
 *       at most {@value #MAX_PAGE_SIZE}), answered with totalItems and totalPages (§5.15).</li>
 * </ul>
 *
 * A size above the maximum is capped; a size or page below 1 is {@code FIELD_INVALID} on that field. A missing
 * value (null) takes the default. gRPC has no null for numbers, so a gRPC method passes 0 as null.
 */
public final class PageArgs {

    /** The largest {@code first} of any scrolled list. */
    public static final int MAX_FIRST = 50;
    public static final int DEFAULT_PAGE_SIZE = 20;
    public static final int MAX_PAGE_SIZE = 100;

    private PageArgs() {
    }

    /**
     * Cursor paging.
     *
     * @param first        items wanted, or null for {@code defaultFirst}
     * @param after        the cursor from the previous page; null or empty means from the start
     * @param defaultFirst the list's default (its contract states it)
     * @param maxFirst     the list's maximum, at most {@value #MAX_FIRST}
     */
    public static CursorPage cursor(Integer first, String after, int defaultFirst, int maxFirst) {
        if (maxFirst < 1 || maxFirst > MAX_FIRST || defaultFirst < 1 || defaultFirst > maxFirst) {
            throw new IllegalArgumentException("need 1 <= defaultFirst <= maxFirst <= " + MAX_FIRST
                    + ", got " + defaultFirst + " and " + maxFirst);
        }
        return new CursorPage(size(first, "first", defaultFirst, maxFirst),
                after == null || after.isEmpty() ? null : after);
    }

    /** Page-number paging; {@code page} and {@code pageSize} may be null for 1 and {@value #DEFAULT_PAGE_SIZE}. */
    public static OffsetPage offset(Integer page, Integer pageSize) {
        if (page != null && page < 1) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "page");
        }
        return new OffsetPage(page == null ? 1 : page, size(pageSize, "pageSize", DEFAULT_PAGE_SIZE, MAX_PAGE_SIZE));
    }

    private static int size(Integer wanted, String field, int defaultSize, int max) {
        if (wanted == null) {
            return defaultSize;
        }
        if (wanted < 1) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, field);
        }
        return Math.min(wanted, max);
    }

    /**
     * A checked cursor request.
     *
     * @param first the number of items to return; fetch {@link #fetchSize()} rows to know whether a next page exists
     * @param after the cursor, or null for the first page
     */
    public record CursorPage(int first, String after) {

        /** One row more than {@code first}: if it comes back, hasNextPage is true (the extra row is not shown). */
        public int fetchSize() {
            return first + 1;
        }

        /** Where to continue, read from {@code after} with the list's codec and filter; empty on the first page. */
        public Optional<CursorCodec.Position> position(CursorCodec codec, String filterHash) {
            return after == null ? Optional.empty() : Optional.of(codec.decode(after, filterHash));
        }
    }

    /** A checked page-number request: {@code LIMIT pageSize OFFSET offset()}. */
    public record OffsetPage(int page, int pageSize) {

        /** The rows to skip; a long, so a very large page number can't overflow. */
        public long offset() {
            return (page - 1L) * pageSize;
        }

        /** The number of pages for {@code totalItems} (0 when there are no items). */
        public int totalPages(long totalItems) {
            if (totalItems < 0) {
                throw new IllegalArgumentException("totalItems must not be negative: " + totalItems);
            }
            return (int) Math.min(Integer.MAX_VALUE, Math.ceilDiv(totalItems, (long) pageSize));
        }
    }
}
