package com.sparta.platform.conventions;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;

import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.sparta.platform.conventions.IdempotencyStore.StoredReply;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.grpc.CallerContext;

import io.grpc.stub.StreamObserver;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link Idempotent} on a unary gRPC method implementation, {@code void method(Request, StreamObserver<Response>)}
 * (CON-04): the key GraphQL forwards in the request's {@code idempotency_key} field.
 *
 * <ul>
 *   <li>Key: {@code idempotency_key}, a UUID; empty where required, or not a UUID: FIELD_INVALID (INVALID_ARGUMENT)
 *       with field idempotency_key.</li>
 *   <li>Owner: the caller's user ({@code x-user-id}); calls between services carry no user (CON-02) and share the
 *       owner {@value #NO_USER}, still per operation.</li>
 *   <li>Request hash: SHA-256 of the request in protobuf's deterministic encoding, without the key.</li>
 *   <li>The method replies into a stand-in observer; the reply reaches the client only after the commit, so a client
 *       never gets a reply for work that rolled back. A method that returns before it has replied (one that answers
 *       later on another thread) fails with an internal error: it can't share the transaction.</li>
 * </ul>
 */
final class GrpcIdempotency implements MethodInterceptor {

    static final String KEY_FIELD = "idempotency_key";
    static final String NO_USER = "service";
    private static final Pattern UUID_FORMAT =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final ObjectProvider<IdempotentRunner> runner;
    private final ObjectProvider<JsonMapper> json;

    GrpcIdempotency(ObjectProvider<IdempotentRunner> runner, ObjectProvider<JsonMapper> json) {
        this.runner = runner;
        this.json = json;
    }

    @Override
    public Object invoke(MethodInvocation invocation) throws Throwable {
        Method method = invocation.getMethod();
        Idempotent idempotent = AnnotatedElementUtils.findMergedAnnotation(method, Idempotent.class);
        Object[] arguments = invocation.getArguments();
        if (idempotent == null || arguments.length != 2 || !(arguments[0] instanceof Message request)
                || !(arguments[1] instanceof StreamObserver<?> client)) {
            return invocation.proceed();
        }
        FieldDescriptor keyField = request.getDescriptorForType().findFieldByName(KEY_FIELD);
        String keyText = keyField == null ? "" : String.valueOf(request.getField(keyField)).strip();
        if (keyText.isEmpty()) {
            if (idempotent.required()) {
                throw new SpartaException(ErrorCode.FIELD_INVALID, KEY_FIELD);
            }
            return invocation.proceed();
        }
        if (!UUID_FORMAT.matcher(keyText).matches()) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, KEY_FIELD);
        }
        String user = CallerContext.current().userId();
        var record = new IdempotencyRecord(idempotent.scope(), user == null ? NO_USER : user,
                UUID.fromString(keyText), requestHash(request.toBuilder().clearField(keyField).build()));
        Class<?> responseType = responseType(method);
        JsonMapper mapper = json.getObject();

        Message reply = runner.getObject().run(record, idempotent.store(), () -> {
            var standIn = new Reply();
            arguments[1] = standIn;
            proceed(invocation);
            return standIn.result();
        }, new IdempotentRunner.Replies<>() {
            @Override
            public StoredReply store(Message result) {
                return new StoredReply(200, mapper.writeValueAsString(
                        Map.of("proto", Base64.getEncoder().encodeToString(result.toByteArray()))));
            }

            @Override
            public Message replay(StoredReply stored) {
                String bytes = (String) mapper.readValue(stored.body(), Map.class).get("proto");
                return parse(responseType, Base64.getDecoder().decode(bytes));
            }
        });
        @SuppressWarnings("unchecked")
        StreamObserver<Object> out = (StreamObserver<Object>) client;
        out.onNext(reply);   // after the commit
        out.onCompleted();
        return null;
    }

    /** What start-up refuses on a gRPC method with @Idempotent; null when it is fine. */
    static String problem(Method method) {
        Class<?>[] parameters = method.getParameterTypes();
        if (parameters.length != 2 || !Message.class.isAssignableFrom(parameters[0])
                || !StreamObserver.class.isAssignableFrom(parameters[1]) || method.getReturnType() != void.class) {
            return "is not a unary gRPC method (Request, StreamObserver<Response>)";
        }
        if (descriptorHasNoKey(parameters[0])) {
            return "has a request without the field " + KEY_FIELD;
        }
        return null;
    }

    private static boolean descriptorHasNoKey(Class<?> requestType) {
        try {
            var descriptor = (com.google.protobuf.Descriptors.Descriptor) requestType.getMethod("getDescriptor")
                    .invoke(null);
            FieldDescriptor field = descriptor.findFieldByName(KEY_FIELD);
            return field == null || field.getJavaType() != FieldDescriptor.JavaType.STRING || field.isRepeated();
        } catch (ReflectiveOperationException e) {
            return true;
        }
    }

    private static Class<?> responseType(Method method) {
        Type observer = method.getGenericParameterTypes()[1];
        if (observer instanceof ParameterizedType type && type.getActualTypeArguments()[0] instanceof Class<?> c) {
            return c;
        }
        throw new IllegalStateException("can't tell the response type of " + method.getName());
    }

    private static Message parse(Class<?> responseType, byte[] bytes) {
        try {
            var builder = (Message.Builder) responseType.getMethod("newBuilder").invoke(null);
            return builder.mergeFrom(bytes).build();
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException("a stored reply of " + responseType.getSimpleName() + " can't be read", e);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(responseType + " is not a generated protobuf message", e);
        }
    }

    static String requestHash(Message withoutKey) {
        try {
            var bytes = new ByteArrayOutputStream();
            CodedOutputStream out = CodedOutputStream.newInstance(bytes);
            out.useDeterministicSerialization();   // map fields in key order, so the same request gives the same bytes
            withoutKey.writeTo(out);
            out.flush();
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void proceed(MethodInvocation invocation) {
        try {
            invocation.proceed();
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }

    /** Stands in for the client's observer while the method runs: one reply, or one error. */
    private static final class Reply implements StreamObserver<Object> {

        private Message value;
        private Throwable error;
        private boolean completed;

        @Override
        public void onNext(Object next) {
            if (value != null) {
                throw new IllegalStateException("an idempotent gRPC method replies once");
            }
            value = (Message) next;
        }

        @Override
        public void onError(Throwable t) {
            error = t;
        }

        @Override
        public void onCompleted() {
            completed = true;
        }

        Message result() {
            if (error instanceof RuntimeException e) {
                throw e;   // a SpartaException is stored when it is a business error; anything else rolls back
            }
            if (error != null) {
                throw new IllegalStateException(error);
            }
            if (value == null || !completed) {
                throw new IllegalStateException("an idempotent gRPC method must reply before it returns");
            }
            return value;
        }
    }
}
