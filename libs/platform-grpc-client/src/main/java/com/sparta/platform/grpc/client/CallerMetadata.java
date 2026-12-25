package com.sparta.platform.grpc.client;

import com.sparta.platform.core.grpc.CallerContext;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall.SimpleForwardingClientCall;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import org.slf4j.MDC;

/**
 * Puts who a call is for on every call of GrpcClients (CON-02, A-14, AC-7):
 * <ul>
 *   <li>{@code x-request-id}: of the call being served ({@link CallerContext#current()}), else of the log context
 *       (an HTTP request, PLT-01), so one request has one id across every service it reaches;</li>
 *   <li>{@code x-user-id}, {@code x-user-role}: only when GraphQL calls, for the user it acts for. Any other caller
 *       sends none, also when its code set them: a service never passes a user on.</li>
 * </ul>
 */
final class CallerMetadata implements ClientInterceptor {

    private final boolean passesUser;

    CallerMetadata(boolean passesUser) {
        this.passesUser = passesUser;
    }

    @Override
    public <Q, R> ClientCall<Q, R> interceptCall(MethodDescriptor<Q, R> method, CallOptions options, Channel next) {
        return new SimpleForwardingClientCall<>(next.newCall(method, options)) {
            @Override
            public void start(Listener<R> listener, Metadata headers) {
                CallerContext caller = CallerContext.current();
                headers.discardAll(CallerContext.USER_ID);
                headers.discardAll(CallerContext.USER_ROLE);
                if (passesUser && caller.hasUser()) {
                    headers.put(CallerContext.USER_ID, caller.userId());
                    if (caller.role() != null) {
                        headers.put(CallerContext.USER_ROLE, caller.role());
                    }
                }
                String requestId = caller.requestId() != null ? caller.requestId()
                        : CallerContext.of(null, null, MDC.get(CallerContext.MDC_REQUEST_ID)).requestId();
                if (requestId != null) {
                    headers.discardAll(CallerContext.REQUEST_ID);
                    headers.put(CallerContext.REQUEST_ID, requestId);
                }
                super.start(listener, headers);
            }
        };
    }
}
