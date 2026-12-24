package com.sparta.platform.grpc;

import com.sparta.platform.core.grpc.CallerContext;
import com.sparta.platform.web.RequestIds;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.ForwardingServerCallListener.SimpleForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.opentelemetry.api.trace.Span;

import org.slf4j.MDC;

/**
 * gRPC side of the request id (PLT-01 main flow step 7): read from metadata key x-request-id when it
 * is a valid UUID, otherwise created; kept in the gRPC Context and in the log context of each callback.
 * The caller (CON-02): while the call is served, {@link CallerContext#current()} gives the user and role of
 * x-user-id and x-user-role and this request id, and the calls it makes to other services carry the id on.
 */
public class GrpcRequestIdInterceptor implements ServerInterceptor {

    public static final Metadata.Key<String> KEY =
            Metadata.Key.of(RequestIds.GRPC_METADATA_KEY, Metadata.ASCII_STRING_MARSHALLER);
    public static final Context.Key<String> CONTEXT_KEY = Context.key(RequestIds.MDC_KEY);

    @Override
    public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
            ServerCallHandler<Q, R> next) {
        String requestId = RequestIds.acceptOrCreate(headers.get(KEY));
        Context context = CallerContext.fromHeaders(headers).withRequestId(requestId)
                .attachTo(Context.current().withValue(CONTEXT_KEY, requestId));
        ServerCall.Listener<Q> listener = Contexts.interceptCall(context, call, headers, next);
        return new SimpleForwardingServerCallListener<>(listener) {
            private void withId(Runnable action) {
                MDC.put(RequestIds.MDC_KEY, requestId);
                Span.current().setAttribute("sparta.request_id", requestId);
                try {
                    action.run();
                } finally {
                    MDC.remove(RequestIds.MDC_KEY);
                }
            }

            @Override
            public void onMessage(Q message) {
                withId(() -> super.onMessage(message));
            }

            @Override
            public void onHalfClose() {
                withId(super::onHalfClose);
            }

            @Override
            public void onCancel() {
                withId(super::onCancel);
            }

            @Override
            public void onComplete() {
                withId(super::onComplete);
            }

            @Override
            public void onReady() {
                withId(super::onReady);
            }
        };
    }
}
