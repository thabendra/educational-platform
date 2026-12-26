package com.sparta.platform.conventions;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.error.ErrorReplies;
import com.sparta.platform.web.RequestIdFilter;

import org.springframework.core.Ordered;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * CON-04: a request with a body must be application/json in UTF-8 (no charset, or charset=utf-8); anything else
 * is refused with 415 UNSUPPORTED_MEDIA_TYPE before Spring MVC reads it. Without this, a form post would bind to
 * request parameters, a String body would take text/plain, and another charset would garble the text. Requests
 * without a body (GET, an action with no body) are not checked.
 */
public class JsonOnlyFilter extends OncePerRequestFilter implements Ordered {

    /** After the request id (so the 415 carries it) and the body size limit. */
    public static final int ORDER = RequestIdFilter.ORDER + 20;

    private final ErrorReplies errors;

    public JsonOnlyFilter(ErrorReplies errors) {
        this.errors = errors;
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (hasBody(request) && !isJsonUtf8(request.getContentType())) {
            errors.write(request, response, ErrorCode.UNSUPPORTED_MEDIA_TYPE);
            return;
        }
        chain.doFilter(request, response);
    }

    /** A body is announced by a length above 0 or by chunked transfer (no length known up front). */
    static boolean hasBody(HttpServletRequest request) {
        return request.getContentLengthLong() > 0 || request.getHeader("Transfer-Encoding") != null;
    }

    /** application/json with no charset or charset=utf-8, any case; other parameters are ignored. */
    static boolean isJsonUtf8(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return false;
        }
        MediaType type;
        try {
            type = MediaType.parseMediaType(contentType);
        } catch (InvalidMediaTypeException e) {
            return false;
        }
        if (!MediaType.APPLICATION_JSON.equalsTypeAndSubtype(type)) {
            return false;
        }
        String charset = type.getParameter("charset");
        return charset == null || unquote(charset).equalsIgnoreCase("utf-8");
    }

    private static String unquote(String value) {
        return value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")
                ? value.substring(1, value.length() - 1) : value;
    }
}
