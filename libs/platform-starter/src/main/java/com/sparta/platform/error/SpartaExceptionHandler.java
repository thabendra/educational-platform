package com.sparta.platform.error;

import jakarta.servlet.http.HttpServletRequest;

import com.sparta.platform.web.MaxRequestSizeFilter.PayloadTooLargeException;
import com.sparta.platform.web.RequestIds;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DatabindException;

/**
 * Turns every error inside Spring MVC into the Error schema with a catalogue code and message
 * (PLT-01). Stack traces and internal messages never reach the client; a 500 is logged at ERROR
 * with the stack trace and the request id. It has the lowest order, so a feature's own advice wins.
 */
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
public class SpartaExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(SpartaExceptionHandler.class);

    private final ErrorCatalogue catalogue;

    public SpartaExceptionHandler(ErrorCatalogue catalogue) {
        this.catalogue = catalogue;
    }

    /** Everything Spring MVC does not handle itself: a bug (500) or a down dependency (503). */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> handleUnexpected(Exception ex, WebRequest request) {
        if (Unavailability.isUnavailable(ex)) {
            log.atWarn().addKeyValue("event", "dependency.unavailable")
                    .addKeyValue("path", path(request)).addKeyValue("method", method(request))
                    .addKeyValue("exception", ex.getClass().getName())
                    .log("dependency.unavailable");
            return reply(PlatformErrorCodes.SERVICE_UNAVAILABLE, null, new HttpHeaders(), request);
        }
        logFailure(ex, request);
        return reply(PlatformErrorCodes.INTERNAL_ERROR, null, new HttpHeaders(), request);
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, @Nullable Object body, HttpHeaders headers,
            HttpStatusCode statusCode, WebRequest request) {
        if (findCause(ex, PayloadTooLargeException.class) != null) {
            return reply(PlatformErrorCodes.PAYLOAD_TOO_LARGE, null, headers, request);
        }
        String code = codeFor(statusCode);
        if (PlatformErrorCodes.INTERNAL_ERROR.equals(code)) {
            logFailure(ex, request);
        }
        String field = PlatformErrorCodes.FIELD_INVALID.equals(code) ? fieldOf(ex) : null;
        return reply(code, field, headers, request);
    }

    /** The catalogue code for a status Spring MVC chose. */
    static String codeFor(HttpStatusCode status) {
        return switch (status.value()) {
            case 404 -> PlatformErrorCodes.NOT_FOUND;
            case 405 -> PlatformErrorCodes.METHOD_NOT_ALLOWED;
            case 406, 415 -> PlatformErrorCodes.UNSUPPORTED_MEDIA_TYPE;
            case 413 -> PlatformErrorCodes.PAYLOAD_TOO_LARGE;
            case 503 -> PlatformErrorCodes.SERVICE_UNAVAILABLE;
            default -> status.is4xxClientError() ? PlatformErrorCodes.FIELD_INVALID : PlatformErrorCodes.INTERNAL_ERROR;
        };
    }

    /** The request field that caused a 400, as a JSON path when known (items[0].name), else null. */
    static @Nullable String fieldOf(Exception ex) {
        if (ex instanceof MethodArgumentNotValidException invalid) {
            FieldError error = invalid.getBindingResult().getFieldError();
            return error != null ? error.getField() : null;
        }
        if (ex instanceof MissingServletRequestParameterException missing) {
            return missing.getParameterName();
        }
        if (ex instanceof TypeMismatchException mismatch) {
            return mismatch.getPropertyName();
        }
        if (ex instanceof HttpMessageNotReadableException) {
            DatabindException databind = findCause(ex, DatabindException.class);
            return databind != null ? jsonPath(databind) : null;
        }
        return null;
    }

    static @Nullable String jsonPath(DatabindException ex) {
        StringBuilder path = new StringBuilder();
        for (JacksonException.Reference ref : ex.getPath()) {
            if (ref.getPropertyName() != null) {
                if (!path.isEmpty()) {
                    path.append('.');
                }
                path.append(ref.getPropertyName());
            } else if (ref.getIndex() >= 0) {
                path.append('[').append(ref.getIndex()).append(']');
            }
        }
        return path.isEmpty() ? null : path.toString();
    }

    private ResponseEntity<Object> reply(String code, @Nullable String field, HttpHeaders headers, WebRequest request) {
        ErrorCatalogue.Entry entry = catalogue.get(code);
        HttpServletRequest servletRequest = ((NativeWebRequest) request).getNativeRequest(HttpServletRequest.class);
        String requestId = servletRequest != null ? RequestIds.of(servletRequest) : RequestIds.newId();
        HttpHeaders replyHeaders = new HttpHeaders();
        replyHeaders.putAll(headers);
        replyHeaders.setContentType(MediaType.APPLICATION_JSON);
        return ResponseEntity.status(entry.http()).headers(replyHeaders).body(ErrorReply.of(entry, field, requestId));
    }

    private static void logFailure(Exception ex, WebRequest request) {
        log.atError().setCause(ex)
                .addKeyValue("event", "request.failed")
                .addKeyValue("path", path(request))
                .addKeyValue("method", method(request))
                .log("request.failed");
    }

    private static @Nullable String path(WebRequest request) {
        HttpServletRequest r = ((NativeWebRequest) request).getNativeRequest(HttpServletRequest.class);
        return r != null ? r.getRequestURI() : null;
    }

    private static @Nullable String method(WebRequest request) {
        HttpServletRequest r = ((NativeWebRequest) request).getNativeRequest(HttpServletRequest.class);
        return r != null ? r.getMethod() : null;
    }

    static <T extends Throwable> @Nullable T findCause(Throwable ex, Class<T> type) {
        for (Throwable t = ex; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (type.isInstance(t)) {
                return type.cast(t);
            }
        }
        return null;
    }
}
