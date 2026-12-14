package com.sparta.platform.error;

import java.io.IOException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import com.sparta.platform.web.RequestIds;

import org.springframework.http.MediaType;

import tools.jackson.databind.json.JsonMapper;

/** Builds and writes Error replies, for code that runs outside Spring MVC (filters, the error page). */
public class ErrorReplies {

    private final ErrorCatalogue catalogue;
    private final JsonMapper mapper;

    public ErrorReplies(ErrorCatalogue catalogue, JsonMapper mapper) {
        this.catalogue = catalogue;
        this.mapper = mapper;
    }

    public ErrorCatalogue catalogue() {
        return catalogue;
    }

    public ErrorReply reply(String code, String field, HttpServletRequest request) {
        return ErrorReply.of(catalogue.get(code), field, RequestIds.of(request));
    }

    /** Writes the reply with the code's HTTP status, unless the response is already on its way. */
    public void write(HttpServletRequest request, HttpServletResponse response, String code) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        ErrorCatalogue.Entry entry = catalogue.get(code);
        response.resetBuffer();
        response.setStatus(entry.http());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.setHeader(RequestIds.HEADER, RequestIds.of(request));
        response.setHeader("Cache-Control", "no-store");
        mapper.writeValue(response.getOutputStream(), ErrorReply.of(entry, null, RequestIds.of(request)));
    }
}
