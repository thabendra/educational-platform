package com.sparta.platform.error;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.core.io.ClassPathResource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * The error codes of contracts/errors/error-catalogue.yaml with their HTTP status and message.
 * Messages are always taken from here, so no internal text reaches a client.
 * (PLT-03 replaces the string codes with a generated enum.)
 */
public final class ErrorCatalogue {

    static final String LOCATION = "sparta/contracts/error-catalogue.yaml";

    public record Entry(String code, int http, String message) {
    }

    private final Map<String, Entry> entries;

    ErrorCatalogue(Map<String, Entry> entries) {
        this.entries = Collections.unmodifiableMap(entries);
    }

    public static ErrorCatalogue load() {
        return load(LOCATION);
    }

    @SuppressWarnings("unchecked")
    static ErrorCatalogue load(String location) {
        try (InputStream in = new ClassPathResource(location).getInputStream()) {
            Map<String, Object> yaml = new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
            Map<String, Map<String, Object>> codes = (Map<String, Map<String, Object>>) yaml.get("codes");
            Map<String, Entry> entries = new LinkedHashMap<>();
            codes.forEach((code, e) -> entries.put(code,
                    new Entry(code, ((Number) e.get("http")).intValue(), String.valueOf(e.get("message")))));
            return new ErrorCatalogue(entries);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + location + " from the platform starter", e);
        }
    }

    /** The entry for a code; a code missing from the catalogue is a bug, so this fails loudly. */
    public Entry get(String code) {
        Entry entry = entries.get(code);
        if (entry == null) {
            throw new IllegalStateException("Error code " + code + " is not in the error catalogue");
        }
        return entry;
    }

    public boolean contains(String code) {
        return entries.containsKey(code);
    }
}
