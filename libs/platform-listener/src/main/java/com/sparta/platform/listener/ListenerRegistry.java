package com.sparta.platform.listener;

import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.core.MethodIntrospector;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.util.ReflectionUtils;

/**
 * Every {@link SpartaListener} method of the service, found at start-up and looked up by (queue, type) (PLT-05).
 * A wrong method shape or a second handler for the same (queue, type) stops start-up, naming the method.
 */
final class ListenerRegistry implements BeanPostProcessor {

    /** One handler method. {@code withEnvelope}: event queues get (Envelope, payload), others (message) only. */
    record Handler(String queue, String type, boolean dedupe, Object bean, Method method, boolean withEnvelope,
            Type payloadType) {

        String describe() {
            return method.getDeclaringClass().getName() + "." + method.getName();
        }
    }

    private record Key(String queue, String type) {
    }

    private final Map<Key, Handler> handlers = new ConcurrentHashMap<>();

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        register(bean);
        return bean;
    }

    /** Finds the bean's {@link SpartaListener} methods. */
    void register(Object bean) {
        Class<?> target = AopUtils.getTargetClass(bean);
        Map<Method, SpartaListener> found = MethodIntrospector.selectMethods(target,
                (MethodIntrospector.MetadataLookup<SpartaListener>) method ->
                        AnnotatedElementUtils.findMergedAnnotation(method, SpartaListener.class));
        found.forEach((method, listener) -> add(bean, method, listener));
    }

    private void add(Object bean, Method method, SpartaListener listener) {
        String where = method.getDeclaringClass().getName() + "." + method.getName();
        if (listener.queue().isBlank() || listener.queue().length() > ProcessedEvents.MAX_CONSUMER) {
            throw new IllegalStateException("@SpartaListener " + where + ": queue must be 1 to "
                    + ProcessedEvents.MAX_CONSUMER + " characters: " + listener.queue());
        }
        if (listener.type().isBlank() || listener.type().length() > ProcessedEvents.MAX_TYPE) {
            throw new IllegalStateException("@SpartaListener " + where + ": type must be 1 to "
                    + ProcessedEvents.MAX_TYPE + " characters: " + listener.type());
        }
        Class<?>[] parameters = method.getParameterTypes();
        boolean withEnvelope;
        Type payloadType;
        if (parameters.length == 2 && parameters[0] == Envelope.class && parameters[1] != Envelope.class) {
            withEnvelope = true;
            payloadType = method.getGenericParameterTypes()[1];
        } else if (parameters.length == 1 && parameters[0] != Envelope.class) {
            withEnvelope = false;
            payloadType = method.getGenericParameterTypes()[0];
        } else {
            throw new IllegalStateException("@SpartaListener " + where + " must take (Envelope, payload) for an event "
                    + "queue or (message) for a job or result queue");
        }
        Method invocable = AopUtils.selectInvocableMethod(method, bean.getClass());
        ReflectionUtils.makeAccessible(invocable);
        Handler handler = new Handler(listener.queue(), listener.type(), listener.dedupe(), bean, invocable,
                withEnvelope, payloadType);
        Handler before = handlers.putIfAbsent(new Key(listener.queue(), listener.type()), handler);
        if (before != null && !before.method().equals(invocable)) {
            throw new IllegalStateException("two @SpartaListener handlers for queue " + listener.queue() + " and type "
                    + listener.type() + ": " + before.describe() + " and " + where);
        }
    }

    /** The handler of (queue, type), or null when this service has none. */
    Handler find(String queue, String type) {
        return handlers.get(new Key(queue, type));
    }

    /** Every handler: the queues to listen to and the start-up check against events.yaml use it. */
    Collection<Handler> all() {
        return List.copyOf(handlers.values());
    }
}
