package com.sparta.platform.conventions;

import java.text.Normalizer;

import tools.jackson.core.JsonParser;
import tools.jackson.databind.BeanProperty;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.deser.jdk.StringDeserializer;
import tools.jackson.databind.module.SimpleModule;

/**
 * The text rules of CON-04 for every String of a REST request body (strings in lists too), before validation:
 * <ol>
 * <li>trimmed at both ends: Unicode white space, the no-break spaces too;</li>
 * <li>Unicode NFC, so "e" + combining accent and "é" are the same text;</li>
 * <li>a control character (Unicode Cc, tab included) is refused: 400 FIELD_INVALID naming the field. A
 * {@link MultiLine} field keeps new lines, as \n;</li>
 * <li>empty after trimming means missing: null.</li>
 * </ol>
 * Lengths are then counted in characters with {@link TextLength}. Only request bodies: events, Redis values and AWS
 * replies are our own data, and are read as they were written.
 */
public final class TextNormalizer extends ValueDeserializer<String> {

    private static final TextNormalizer SINGLE_LINE = new TextNormalizer(false);
    private static final TextNormalizer MULTI_LINE = new TextNormalizer(true);

    private final boolean multiLine;

    private TextNormalizer(boolean multiLine) {
        this.multiLine = multiLine;
    }

    /** The Jackson module with this reader for String; platform-web adds it to the REST request mapper. */
    public static SimpleModule module() {
        return new SimpleModule("sparta-text").addDeserializer(String.class, SINGLE_LINE);
    }

    @Override
    public ValueDeserializer<?> createContextual(DeserializationContext context, BeanProperty property) {
        return property != null && property.getAnnotation(MultiLine.class) != null ? MULTI_LINE : SINGLE_LINE;
    }

    @Override
    public String deserialize(JsonParser parser, DeserializationContext context) {
        String text = StringDeserializer.instance.deserialize(parser, context);
        if (text == null) {
            return null;
        }
        try {
            return normalize(text, multiLine);
        } catch (IllegalArgumentException e) {
            // The value stays out of the message: it is user input, and messages reach logs.
            return context.reportInputMismatch(this, e.getMessage());
        }
    }

    /**
     * The cleaned text, or null when nothing is left. Also for text that comes in another way than a REST body, such
     * as a gRPC request's string fields, which proto3 sends as "" when unset (ACC-11): the same rules everywhere.
     *
     * @param multiLine whether new lines are kept (as \n); otherwise they are refused like any control character
     * @throws IllegalArgumentException when it holds a refused control character
     */
    public static String normalize(String text, boolean multiLine) {
        String lines = multiLine ? text.replace("\r\n", "\n").replace('\r', '\n') : text;
        String trimmed = trim(Normalizer.normalize(lines, Normalizer.Form.NFC));
        if (trimmed.isEmpty()) {
            return null;
        }
        for (int i = 0; i < trimmed.length(); ) {
            int c = trimmed.codePointAt(i);
            if (Character.getType(c) == Character.CONTROL && !(multiLine && c == '\n')) {
                throw new IllegalArgumentException("text contains a control character");
            }
            i += Character.charCount(c);
        }
        return trimmed;
    }

    private static String trim(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && blank(text.charAt(start))) {
            start++;
        }
        while (end > start && blank(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(start, end);
    }

    /** White space by Java or by Unicode (Zs: the no-break spaces U+00A0, U+2007, U+202F that strip() keeps). */
    private static boolean blank(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }

    @Override
    public boolean isCachable() {
        return true;
    }
}
