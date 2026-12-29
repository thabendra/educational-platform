package com.sparta.account.admin;

import com.sparta.platform.conventions.TextNormalizer;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

/**
 * The search box of the Customers and Vendors pages (ACC-13, FR-CM-02, FR-VM-02): CON-04's text rules (it comes over
 * gRPC, untrimmed, "" when unset), at most {@value #MAX} characters, and a LIKE pattern in which {@code % _ \} match
 * themselves (AC-6).
 */
public final class SearchText {

    /** The longest search, in characters. */
    public static final int MAX = 100;

    private SearchText() {
    }

    /**
     * The cleaned search, or null for "all": trimmed, NFC; empty is null.
     *
     * @throws SpartaException FIELD_INVALID on {@code search}: a control character, or longer than {@value #MAX}
     */
    public static String clean(String text) {
        String cleaned;
        try {
            cleaned = text == null ? null : TextNormalizer.normalize(text, false);
        } catch (IllegalArgumentException e) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "search");
        }
        if (cleaned != null && cleaned.codePointCount(0, cleaned.length()) > MAX) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "search");
        }
        return cleaned;
    }

    /**
     * The pattern for {@code lower(column) LIKE lower(:pattern) ESCAPE '\'}: the search anywhere in the column, with
     * {@code \}, {@code %} and {@code _} escaped so they are no wildcards.
     */
    public static String contains(String search) {
        StringBuilder pattern = new StringBuilder(search.length() + 2).append('%');
        for (int i = 0; i < search.length(); i++) {
            char c = search.charAt(i);
            if (c == '\\' || c == '%' || c == '_') {
                pattern.append('\\');
            }
            pattern.append(c);
        }
        return pattern.append('%').toString();
    }
}
