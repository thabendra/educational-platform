package com.sparta.platform.error;

import java.io.IOException;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.RestErrorMapper;
import com.sparta.platform.web.RequestIds;

import org.springframework.http.MediaType;

import tools.jackson.databind.json.JsonMapper;

/** Writes Error replies for code that runs outside Spring MVC (filters, the error page). */
public class ErrorReplies {

    private final JsonMapper mapper;

    public ErrorReplies(JsonMapper mapper) {
        this.mapper = mapper;
    }

    /** Writes the reply with the code's HTTP status, unless the response is already on its way. */
    public void write(HttpServletRequest request, HttpServletResponse response, ErrorCode code) throws IOException {
        write(request, response, code, null, null);
    }

    /** Same, with the field and details of a SpartaException ({@code field} and {@code details} may be null). */
    public void write(HttpServletRequest request, HttpServletResponse response, ErrorCode code, String field,
            Map<String, ?> details) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        String requestId = RequestIds.of(request);
        response.resetBuffer();
        response.setStatus(code.httpStatus());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.setHeader(RequestIds.HEADER, requestId);
        response.setHeader("Cache-Control", "no-store");
        mapper.writeValue(response.getOutputStream(), RestErrorMapper.toReply(code, field, details, requestId));
    }
}
