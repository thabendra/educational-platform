package com.sparta.platform.listener;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a method of a Spring bean as the handler of one message type on one queue (PLT-05):
 *
 * <pre>{@code
 * @SpartaListener(queue = "sparta-notification--video-events", type = "video.published")
 * void onPublished(Envelope envelope, VideoPublished payload) { ... }
 *
 * @SpartaListener(queue = "sparta-results", type = "video.processed", dedupe = false)
 * void onResult(VideoProcessed result) { ... }
 * }</pre>
 *
 * <ul>
 *   <li>Event queues (the body is the Envelope): {@code (Envelope, payload)}. Job and result queues (the body is the
 *       message itself): {@code (message)}. Any other shape stops start-up, naming the method.</li>
 *   <li>The method runs inside the transaction the base opens, after the processed_events mark; it must not open its
 *       own. When it throws, everything rolls back and the message comes back later.</li>
 *   <li>One handler per (queue, type): a second one stops start-up.</li>
 *   <li>The payload is read with the lenient mapper (unknown fields are ignored); its class is any plain class (or a
 *       JsonNode) until CON-01 generates them.</li>
 * </ul>
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface SpartaListener {

    /** The queue address, e.g. {@code sparta-notification--video-events}; it is also the processed_events consumer. */
    String queue();

    /** The message type, e.g. {@code video.published} (the message's type attribute). */
    String type();

    /** False only for handlers that are safe to repeat (versioned copies, a conditional status update): no mark. */
    boolean dedupe() default true;
}
