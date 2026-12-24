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
 * @SpartaListener(queue = Channels.NOTIFICATION_VIDEO_EVENTS, type = EventTypes.Names.VIDEO_PUBLISHED)
 * void onPublished(Envelope<VideoPublished> event) { ... event.payload().channelName() ... }
 *
 * @SpartaListener(queue = Channels.RESULTS, type = EventTypes.Names.PROCESSING_RESULT, dedupe = false)
 * void onResult(ProcessingResult result) { ... }
 * }</pre>
 *
 * <ul>
 *   <li>Event queues (the body is the Envelope): {@code (Envelope<payload record>)}. Job and result queues (the body
 *       is the message itself): {@code (message)}. Any other shape stops start-up, naming the method.</li>
 *   <li>The names come from the generated Channels and EventTypes.Names (CON-01), so a typo does not compile. For a
 *       type of events.yaml the payload must be its generated record (VideoPublished for video.published); any other
 *       class stops start-up.</li>
 *   <li>The method runs inside the transaction the base opens, after the processed_events mark; it must not open its
 *       own. When it throws, everything rolls back and the message comes back later.</li>
 *   <li>One handler per (queue, type): a second one stops start-up.</li>
 *   <li>The message is read with the lenient mapper: unknown fields, from a newer sender, are ignored.</li>
 * </ul>
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface SpartaListener {

    /** The queue address, e.g. {@code Channels.NOTIFICATION_VIDEO_EVENTS}; it is also the processed_events consumer. */
    String queue();

    /** The message type, e.g. {@code EventTypes.Names.VIDEO_PUBLISHED} (the message's type attribute). */
    String type();

    /** False only for handlers that are safe to repeat (versioned copies, a conditional status update): no mark. */
    boolean dedupe() default true;
}
