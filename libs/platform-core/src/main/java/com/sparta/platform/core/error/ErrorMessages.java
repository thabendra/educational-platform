package com.sparta.platform.core.error;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The user-facing text of an error: the catalogue message with its {name} placeholders filled from the
 * details. A missing value becomes an empty string and a WARN; the reply still carries its code, and
 * clients act on the code, never on the text (PLT-03 edge case).
 */
public final class ErrorMessages {

    private static final Logger log = LoggerFactory.getLogger(ErrorMessages.class);
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z][A-Za-z0-9_]*)}");

    private ErrorMessages() {
    }

    public static String render(ErrorCode code, Map<String, ?> details) {
        String template = code.message();
        if (template.indexOf('{') < 0) {
            return template;
        }
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder out = new StringBuilder(template.length() + 16);
        while (m.find()) {
            String name = m.group(1);
            Object value = details == null ? null : details.get(name);
            if (value == null) {
                log.atWarn().addKeyValue("event", "error.placeholder_missing")
                        .addKeyValue("errorCode", code.name()).addKeyValue("placeholder", name)
                        .log("error.placeholder_missing");
            }
            m.appendReplacement(out, Matcher.quoteReplacement(value == null ? "" : String.valueOf(value)));
        }
        m.appendTail(out);
        return out.toString();
    }
}
