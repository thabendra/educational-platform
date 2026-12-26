package com.sparta.platform.conventions;

import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;

import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.MethodParameter;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.SynthesizingMethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.sparta.platform.conventions.IdempotencyStore.StoredReply;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link Idempotent} on a REST handler (CON-04): runs after Spring MVC has read and checked the arguments, and before
 * any {@code @Transactional} of the handler, which then joins the idempotency transaction.
 *
 * <ul>
 *   <li>Key: the {@code Idempotency-Key} header, a UUID; missing where required, or not a UUID: 400 FIELD_INVALID
 *       with field Idempotency-Key.</li>
 *   <li>Owner: {@code X-User-Id} (the gateway sets it from the checked token), or for public operations
 *       {@code ip:} and the start of the SHA-256 of the client address (X-Forwarded-For, which the gateway sets to
 *       the one client address).</li>
 *   <li>Request hash: SHA-256 of the request body after the text rules, with every key sorted, plus the path and
 *       query values the handler takes (the same key on another path is other details).</li>
 *   <li>Replay: the stored JSON becomes the handler's return value again, so the reply has the same status
 *       ({@code @ResponseStatus}) and body.</li>
 * </ul>
 */
final class RestIdempotency implements MethodInterceptor {

    static final String KEY_HEADER = "Idempotency-Key";
    static final String USER_HEADER = "X-User-Id";
    static final String CLIENT_IP_HEADER = "X-Forwarded-For";
    private static final Pattern UUID_FORMAT =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final DefaultParameterNameDiscoverer NAMES = new DefaultParameterNameDiscoverer();

    private final ObjectProvider<IdempotentRunner> runner;
    private final ObjectProvider<JsonMapper> json;
    private volatile JsonMapper sorted;

    RestIdempotency(ObjectProvider<IdempotentRunner> runner, ObjectProvider<JsonMapper> json) {
        this.runner = runner;
        this.json = json;
    }

    @Override
    public Object invoke(MethodInvocation invocation) throws Throwable {
        Method method = invocation.getMethod();
        Idempotent idempotent = AnnotatedElementUtils.findMergedAnnotation(method, Idempotent.class);
        HttpServletRequest request = currentRequest();
        if (idempotent == null || request == null) {
            return invocation.proceed();   // called from Java, not through Spring MVC
        }
        String keyText = request.getHeader(KEY_HEADER);
        if (keyText == null || keyText.isBlank()) {
            if (idempotent.required()) {
                throw new SpartaException(ErrorCode.FIELD_INVALID, KEY_HEADER);
            }
            return invocation.proceed();
        }
        if (!UUID_FORMAT.matcher(keyText.strip()).matches()) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, KEY_HEADER);
        }
        var record = new IdempotencyRecord(idempotent.scope(), owner(request), UUID.fromString(keyText.strip()),
                requestHash(method, invocation.getArguments()));
        JsonMapper mapper = json.getObject();
        Type returnType = method.getGenericReturnType();
        int status = status(method);
        try {
            return runner.getObject().run(record, idempotent.store(), () -> proceed(invocation),
                    new IdempotentRunner.Replies<>() {
                        @Override
                        public StoredReply store(Object result) {
                            return new StoredReply(status, result == null ? null : mapper.writeValueAsString(result));
                        }

                        @Override
                        public Object replay(StoredReply reply) {
                            return reply.body() == null ? null
                                    : mapper.readValue(reply.body(), mapper.constructType(returnType));
                        }
                    });
        } catch (CheckedFailure e) {
            throw e.getCause();
        }
    }

    /** The status of a handler's reply: its @ResponseStatus, or 200. */
    static int status(Method method) {
        ResponseStatus annotation = AnnotatedElementUtils.findMergedAnnotation(method, ResponseStatus.class);
        if (annotation == null) {
            annotation = AnnotatedElementUtils.findMergedAnnotation(method.getDeclaringClass(), ResponseStatus.class);
        }
        return annotation == null ? HttpStatus.OK.value() : annotation.code().value();
    }

    /** What start-up refuses on a REST handler with @Idempotent; null when it is fine. */
    static String problem(Method method) {
        if (ResponseEntity.class.isAssignableFrom(method.getReturnType())) {
            return "returns a ResponseEntity; return the body and state the status with @ResponseStatus";
        }
        return null;
    }

    private static Object proceed(MethodInvocation invocation) {
        try {
            return invocation.proceed();
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new CheckedFailure(e);
        }
    }

    private static HttpServletRequest currentRequest() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                ? attributes.getRequest()
                : null;
    }

    static String owner(HttpServletRequest request) {
        String user = request.getHeader(USER_HEADER);
        if (user != null && UUID_FORMAT.matcher(user.strip()).matches()) {
            return user.strip().toLowerCase();
        }
        String forwarded = request.getHeader(CLIENT_IP_HEADER);
        String ip = forwarded == null || forwarded.isBlank() ? request.getRemoteAddr() : forwarded.split(",")[0].strip();
        return "ip:" + sha256(ip).substring(0, 32);
    }

    /** SHA-256 hex of the body, path and query values, each key sorted, so the same request always gives the same. */
    String requestHash(Method method, Object[] arguments) {
        Map<String, Object> request = new TreeMap<>();
        for (int i = 0; i < arguments.length; i++) {
            MethodParameter parameter = SynthesizingMethodParameter.forExecutable(method, i);
            parameter.initParameterNameDiscovery(NAMES);
            if (parameter.hasParameterAnnotation(RequestBody.class)) {
                request.put("body", arguments[i]);
            } else if (parameter.hasParameterAnnotation(PathVariable.class)) {
                PathVariable path = parameter.getParameterAnnotation(PathVariable.class);
                request.put("path." + name(path.name(), parameter), arguments[i]);
            } else if (parameter.hasParameterAnnotation(RequestParam.class)) {
                RequestParam query = parameter.getParameterAnnotation(RequestParam.class);
                request.put("query." + name(query.name(), parameter), arguments[i]);
            }
        }
        return sha256(sortedMapper().writeValueAsString(request));
    }

    private static String name(String given, MethodParameter parameter) {
        return given.isEmpty() ? String.valueOf(parameter.getParameterName()) : given;
    }

    private JsonMapper sortedMapper() {
        JsonMapper mapper = sorted;
        if (mapper == null) {
            mapper = json.getObject().rebuild()
                    .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
                    .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                    .build();
            sorted = mapper;
        }
        return mapper;
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Carries a checked exception of the handler through the runner, which takes a Supplier. */
    private static final class CheckedFailure extends RuntimeException {
        CheckedFailure(Throwable cause) {
            super(cause);
        }
    }
}
