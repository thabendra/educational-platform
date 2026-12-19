package com.sparta.platform.logging;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;

import org.slf4j.event.KeyValuePair;
import org.springframework.boot.json.JsonWriter;
import org.springframework.boot.logging.structured.StructuredLogFormatter;
import org.springframework.core.env.Environment;

/**
 * One JSON object per line on stdout (PLT-01, field names of PLT-08 log_format): @timestamp, level,
 * service, logger, message, request_id, trace_id, span_id, user_id, event_id, then the event's own
 * key-value pairs (event, errorCode, ...) and the stack trace as error.stack.
 *
 * The ids come from the log context (MDC); trace_id and span_id are put there by the OpenTelemetry agent.
 * Fields named like a secret or personal value are masked ({@link LogMasking}).
 */
public class SpartaJsonLogFormatter implements StructuredLogFormatter<ILoggingEvent> {

    /** Log context keys written as fields, under the same name (PLT-08 main flow step 4). */
    private static final String[] CONTEXT_KEYS = {"request_id", "trace_id", "span_id", "user_id", "event_id"};

    private final String service;

    public SpartaJsonLogFormatter(Environment environment) {
        this.service = environment.getProperty("spring.application.name", "unknown");
    }

    @Override
    public String format(ILoggingEvent event) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("@timestamp", Instant.ofEpochMilli(event.getTimeStamp()).toString());
        json.put("level", event.getLevel().toString());
        json.put("service", service);
        json.put("logger", event.getLoggerName());
        json.put("message", event.getFormattedMessage());
        Map<String, String> mdc = event.getMDCPropertyMap();
        for (String key : CONTEXT_KEYS) {
            String value = mdc.get(key);
            if (value != null && !value.isEmpty()) {
                json.put(key, value);
            }
        }
        if (event.getKeyValuePairs() != null) {
            for (KeyValuePair pair : event.getKeyValuePairs()) {
                if (pair.value != null && !json.containsKey(pair.key)) {
                    json.put(pair.key, LogMasking.mask(pair.key, plain(pair.value)));
                }
            }
        }
        if (event.getThrowableProxy() != null) {
            json.put("error.stack", ThrowableProxyUtil.asString(event.getThrowableProxy()));
        }
        return JsonWriter.standard().writeToString(json) + "\n";
    }

    /** Numbers and booleans stay JSON numbers and booleans; anything else is written as text. */
    private static Object plain(Object value) {
        return value instanceof Number || value instanceof Boolean ? value : String.valueOf(value);
    }
}
