package com.sparta.platform.error;

import java.io.IOException;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.web.MaxRequestSizeFilter.PayloadTooLargeException;
import com.sparta.platform.web.RequestIds;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;

/**
 * Replaces Spring Boot's error page: errors that happen outside Spring MVC (in a filter, or in the
 * servlet container itself) also get the Error schema, never an HTML page or a stack trace.
 */
@Controller
@RequestMapping("${server.error.path:${error.path:/error}}")
public class SpartaErrorController implements ErrorController {

    private static final Logger log = LoggerFactory.getLogger(SpartaErrorController.class);

    private final ErrorReplies errors;

    public SpartaErrorController(ErrorReplies errors) {
        this.errors = errors;
    }

    @RequestMapping
    public void error(HttpServletRequest request, HttpServletResponse response) throws IOException {
        Object status = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
        Throwable exception = (Throwable) request.getAttribute(RequestDispatcher.ERROR_EXCEPTION);
        int statusCode = status instanceof Integer i ? i : 500;

        SpartaException sparta = exception != null ? SpartaExceptionHandler.findCause(exception, SpartaException.class) : null;
        if (sparta != null) {
            errors.write(request, response, sparta.code(), sparta.field(), sparta.details());
            return;
        }

        ErrorCode code;
        if (exception != null && SpartaExceptionHandler.findCause(exception, PayloadTooLargeException.class) != null) {
            code = ErrorCode.PAYLOAD_TOO_LARGE;
        } else if (exception != null && Unavailability.isUnavailable(exception)) {
            code = ErrorCode.SERVICE_UNAVAILABLE;
        } else {
            code = SpartaExceptionHandler.codeFor(HttpStatusCode.valueOf(statusCode));
        }

        if (code == ErrorCode.INTERNAL_ERROR) {
            MDC.put(RequestIds.MDC_KEY, RequestIds.of(request));
            try {
                log.atError().setCause(exception)
                        .addKeyValue("event", "request.failed")
                        .addKeyValue("path", request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI))
                        .addKeyValue("method", request.getMethod())
                        .log("request.failed");
            } finally {
                MDC.remove(RequestIds.MDC_KEY);
            }
        }
        errors.write(request, response, code);
    }
}
