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
 * One JSON object per line on stdout: time, level, service, requestId, traceId, message, logger,
 * then the event's key-value pairs and the stack trace (PLT-01). The trace id is the one the
 * OpenTelemetry agent puts in the log context. Log masking rules come with PLT-08.
 */
public class SpartaJsonLogFormatter implements StructuredLogFormatter<ILoggingEvent> {

    private final String service;

    public SpartaJsonLogFormatter(Environment environment) {
        this.service = environment.getProperty("spring.application.name", "unknown");
    }

    @Override
    public String format(ILoggingEvent event) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("time", Instant.ofEpochMilli(event.getTimeStamp()).toString());
        json.put("level", event.getLevel().toString());
        json.put("service", service);
        Map<String, String> mdc = event.getMDCPropertyMap();
        putIfPresent(json, "requestId", mdc.get("requestId"));
        putIfPresent(json, "traceId", mdc.get("trace_id"));
        putIfPresent(json, "spanId", mdc.get("span_id"));
        json.put("message", event.getFormattedMessage());
        json.put("logger", event.getLoggerName());
        json.put("thread", event.getThreadName());
        if (event.getKeyValuePairs() != null) {
            for (KeyValuePair pair : event.getKeyValuePairs()) {
                if (pair.value != null && !json.containsKey(pair.key)) {
                    json.put(pair.key, pair.value instanceof Number || pair.value instanceof Boolean
                            ? pair.value : String.valueOf(pair.value));
                }
            }
        }
        if (event.getThrowableProxy() != null) {
            json.put("stackTrace", ThrowableProxyUtil.asString(event.getThrowableProxy()));
        }
        return JsonWriter.standard().writeToString(json) + "\n";
    }

    private static void putIfPresent(Map<String, Object> json, String key, String value) {
        if (value != null && !value.isEmpty()) {
            json.put(key, value);
        }
    }
}
