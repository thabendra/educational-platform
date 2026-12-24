package com.sparta.platform.listener;

import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.core.MethodIntrospector;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.util.ReflectionUtils;

import com.sparta.contracts.events.Envelope;
import com.sparta.contracts.events.EventType;
import com.sparta.contracts.events.EventTypes;

/**
 * Every {@link SpartaListener} method of the service, found at start-up and looked up by (queue, type) (PLT-05).
 * A wrong method shape, a payload class that is not the type's record (CON-01) or a second handler for the same
 * (queue, type) stops start-up, naming the method.
 */
final class ListenerRegistry implements BeanPostProcessor {

    /**
     * One handler method. {@code withEnvelope}: event queues get (Envelope&lt;payload&gt;), others (message).
     * {@code payloadType}: the payload record (inside the Envelope) or the message class.
     */
    record Handler(String queue, String type, boolean dedupe, Object bean, Method method, boolean withEnvelope,
            Type payloadType) {

        String describe() {
            return method.getDeclaringClass().getName() + "." + method.getName();
        }
    }

    private record Key(String queue, String type) {
    }

    private final Map<Key, Handler> handlers = new ConcurrentHashMap<>();
    private final QueueContract contract;
    private final String service;

    /** No contract check: for tests with their own queues. */
    ListenerRegistry() {
        this(null, null);
    }

    /**
     * Checks every handler against events.yaml as it is registered (AC-11): its queue exists, its type is one of that
     * queue's messages, and the queue is read by this service (x-consumer.service, §8.5).
     *
     * @param service this service's spring.application.name, e.g. chat
     */
    ListenerRegistry(QueueContract contract, String service) {
        this.contract = contract;
        this.service = service;
    }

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
        checkAgainstContract(where, listener);
        if (method.getParameterCount() != 1) {
            throw new IllegalStateException("@SpartaListener " + where + " must take one parameter: "
                    + "(Envelope<payload record>) for an event queue or (message) for a job or result queue");
        }
        Type parameter = method.getGenericParameterTypes()[0];
        boolean withEnvelope = method.getParameterTypes()[0] == Envelope.class;
        Type payloadType = parameter;
        if (withEnvelope) {
            if (!(parameter instanceof ParameterizedType envelope)
                    || envelope.getActualTypeArguments()[0] instanceof WildcardType
                    || envelope.getActualTypeArguments()[0] instanceof TypeVariable<?>) {
                throw new IllegalStateException("@SpartaListener " + where
                        + " must name its payload: Envelope<VideoPublished>, not a bare Envelope");
            }
            payloadType = envelope.getActualTypeArguments()[0];
        }
        checkPayload(where, listener.type(), withEnvelope, payloadType);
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

    /**
     * A type of events.yaml has one payload record and one shape (CON-01): an event comes in its Envelope, a work-queue
     * message as itself. A handler that declares anything else would fail on its first message, so it stops start-up.
     * Types that are not in events.yaml (this library's own tests) may take any class.
     */
    private static void checkPayload(String where, String type, boolean withEnvelope, Type payloadType) {
        EventType<?> known = EventTypes.of(type).orElse(null);
        if (known == null) {
            return;
        }
        if (known.enveloped() != withEnvelope) {
            throw new IllegalStateException("@SpartaListener " + where + ": " + type + (known.enveloped()
                    ? " is an event: take (Envelope<" + known.payloadClass().getSimpleName() + ">)"
                    : " is a work-queue message without an Envelope: take (" + known.payloadClass().getSimpleName() + ")"));
        }
        if (!known.payloadClass().equals(payloadType)) {
            throw new IllegalStateException("@SpartaListener " + where + ": " + type + " carries "
                    + known.payloadClass().getName() + ", not " + payloadType.getTypeName());
        }
    }

    /** A typo in a queue or type must stop start-up, never leave a handler that silently never runs. */
    private void checkAgainstContract(String where, SpartaListener listener) {
        if (contract == null) {
            return;
        }
        QueueContract.Queue queue = contract.queue(listener.queue());
        if (queue == null) {
            throw new IllegalStateException("@SpartaListener " + where + ": unknown queue " + listener.queue()
                    + " (not in contracts/asyncapi/events.yaml)");
        }
        if (!queue.types().contains(listener.type())) {
            throw new IllegalStateException("@SpartaListener " + where + ": queue " + listener.queue()
                    + " has no message type " + listener.type() + " in contracts/asyncapi/events.yaml " + queue.types());
        }
        if (queue.service() != null) {
            if (service == null || service.isBlank()) {
                throw new IllegalStateException("@SpartaListener " + where
                        + ": spring.application.name is missing, so the queue's owner can't be checked");
            }
            if (!queue.service().equals(service)) {
                throw new IllegalStateException("@SpartaListener " + where + ": queue " + listener.queue() + " is "
                        + queue.service() + "'s queue, not " + service + "'s (each service reads only its own, §8.5)");
            }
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
