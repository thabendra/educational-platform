package com.sparta.platform.web;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import io.opentelemetry.api.trace.Span;

import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * First filter of every request (PLT-01 main flow step 6): sets the request id, puts it in the log
 * context and the trace, and adds X-Request-Id and Cache-Control: no-store to the reply.
 * It also counts the requests in flight for the shutdown log.
 */
public class RequestIdFilter extends OncePerRequestFilter implements Ordered {

    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE;

    private final InFlightRequests inFlight;

    public RequestIdFilter(InFlightRequests inFlight) {
        this.inFlight = inFlight;
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String requestId = RequestIds.acceptOrCreate(request.getHeader(RequestIds.HEADER));
        request.setAttribute(RequestIds.ATTRIBUTE, requestId);
        response.setHeader(RequestIds.HEADER, requestId);
        response.setHeader("Cache-Control", "no-store");
        Span.current().setAttribute("sparta.request_id", requestId);
        MDC.put(RequestIds.MDC_KEY, requestId);
        inFlight.started();
        try {
            chain.doFilter(request, response);
        } finally {
            inFlight.finished();
            MDC.remove(RequestIds.MDC_KEY);
        }
    }
}
