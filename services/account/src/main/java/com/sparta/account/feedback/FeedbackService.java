package com.sparta.account.feedback;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparta.account.feedback.AccountFeedbackProperties.Range;
import com.sparta.account.feedback.FeedbackStore.NewFeedback;
import com.sparta.account.grpc.Callers.Caller;
import com.sparta.contracts.account.v1.FeedbackPriority;
import com.sparta.contracts.account.v1.FeedbackSeverity;
import com.sparta.contracts.account.v1.FeedbackType;
import com.sparta.contracts.account.v1.SubmitFeedbackRequest;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.id.Ids;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Submit feedback (ACC-19, FR-FB-01 to FR-FB-03, CR-15). The caller is a customer (checked by the gRPC method).
 *
 * <ol>
 *   <li>The rules, from the settings (account.feedback.*): type PROBLEM or IMPROVEMENT; a category of that type's
 *       list; severity for a problem and none for an improvement, priority the other way round; title and
 *       description trimmed and within their lengths (title one line, description with line breaks and tabs, no other
 *       control characters, decision D76 a); rating none or 1 to 5. A wrong one is FIELD_INVALID naming the GraphQL
 *       field.</li>
 *   <li>One transaction: the customer's advisory lock, then the insert. The idempotencyKey already sent (a double
 *       click) inserts nothing: the reply is the first item's id (decision D75 a: no other idempotency store).</li>
 *   <li>A new row: the customer's other items of the last 24 hours; per-day (5) or more → roll back,
 *       FEEDBACK_LIMIT. The lock lines up simultaneous submits, so exactly per-day of them pass (AC-4).</li>
 * </ol>
 * A repeat of a submit refused for the limit finds no row: it is checked again. The title and the description are
 * private (the customer's and the Super Admin's): never logged.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class FeedbackService {

    /** account_feedback_submitted_total{type=problem|improvement, result=created|repeat|limit}. */
    static final String METRIC = "account.feedback.submitted";

    private static final Logger log = LoggerFactory.getLogger(FeedbackService.class);

    private final FeedbackStore store;
    private final TransactionTemplate transaction;
    private final AccountFeedbackProperties settings;
    private final MeterRegistry meters;

    public FeedbackService(FeedbackStore store, TransactionTemplate transaction, AccountFeedbackProperties settings,
            MeterRegistry meters) {
        this.store = store;
        this.transaction = transaction;
        this.settings = settings;
        this.meters = meters;
    }

    /** SubmitFeedback: the new item's id, or the first one's for a repeat of the same idempotencyKey. */
    public UUID submit(Caller customer, SubmitFeedbackRequest request) {
        NewFeedback item = checked(customer.userId(), request);
        String type = item.type().toLowerCase(Locale.ROOT);
        UUID newId = Ids.newId();
        UUID id;
        try {
            id = transaction.execute(tx -> {
                store.lockCustomer(item.customerId());
                if (store.insert(newId, item).isEmpty()) {
                    return store.find(item.customerId(), item.clientRequestId()).orElseThrow();   // a repeat
                }
                if (store.countLastDay(item.customerId(), newId) >= settings.perDay()) {
                    throw new SpartaException(ErrorCode.FEEDBACK_LIMIT);   // rolls the insert back
                }
                return newId;
            });
        } catch (SpartaException e) {
            if (e.code() == ErrorCode.FEEDBACK_LIMIT) {
                meters.counter(METRIC, "type", type, "result", "limit").increment();
            }
            throw e;
        }
        boolean repeat = !newId.equals(id);
        meters.counter(METRIC, "type", type, "result", repeat ? "repeat" : "created").increment();
        log.atInfo().addKeyValue("event", "feedback.submitted").addKeyValue("feedbackId", id)
                .addKeyValue("customerId", item.customerId()).addKeyValue("type", item.type())
                .addKeyValue("category", item.category()).addKeyValue("repeat", repeat).log("feedback.submitted");
        return id;
    }

    /** The request after the rules, as the row it becomes. */
    NewFeedback checked(UUID customerId, SubmitFeedbackRequest request) {
        UUID key;
        try {
            key = UUID.fromString(request.getIdempotencyKey());
        } catch (IllegalArgumentException e) {
            throw invalid("idempotencyKey");
        }
        boolean problem = request.getType() == FeedbackType.PROBLEM;
        if (!problem && request.getType() != FeedbackType.IMPROVEMENT) {
            throw invalid("type");
        }
        String category = suffix(request.getCategory().name(), AccountFeedbackProperties.CATEGORY);
        List<String> categories = problem ? settings.problemCategories() : settings.improvementCategories();
        if (category == null || !categories.contains(category)) {
            throw invalid("category");   // AC-5: a category of the other type
        }
        String severity = suffix(request.getSeverity().name(), AccountFeedbackProperties.SEVERITY);
        String priority = suffix(request.getPriority().name(), AccountFeedbackProperties.PRIORITY);
        boolean noSeverity = request.getSeverity() == FeedbackSeverity.FEEDBACK_SEVERITY_UNSPECIFIED;
        boolean noPriority = request.getPriority() == FeedbackPriority.FEEDBACK_PRIORITY_UNSPECIFIED;
        if (problem ? severity == null || !settings.severities().contains(severity) : !noSeverity) {
            throw invalid("severity");
        }
        if (problem ? !noPriority : priority == null || !settings.priorities().contains(priority)) {
            throw invalid("priority");   // AC-6: a problem with a priority
        }
        String title = text(request.getTitle(), settings.title(), false, "title");
        String description = text(request.getDescription(), settings.description(), true, "description");
        Integer rating = null;
        if (request.hasRating()) {
            if (request.getRating() < 1 || request.getRating() > 5) {
                throw invalid("rating");
            }
            rating = request.getRating();
        }
        return new NewFeedback(customerId, key, request.getType().name(), category, problem ? severity : null,
                problem ? null : priority, title, description, rating);
    }

    /** The name without the proto's prefix, or null when it has none (UNSPECIFIED, UNRECOGNIZED). */
    private static String suffix(String name, String prefix) {
        return name.startsWith(prefix) ? name.substring(prefix.length()) : null;
    }

    /** Trimmed and counted in characters, as the table's char_length check counts them. */
    private static String text(String value, Range length, boolean multiLine, String field) {
        String text = value.strip();
        boolean controls = text.codePoints().anyMatch(c -> Character.isISOControl(c)
                && !(multiLine && (c == '\n' || c == '\r' || c == '\t')));
        if (controls || !length.contains(text.codePointCount(0, text.length()))) {
            throw invalid(field);
        }
        return text;
    }

    private static SpartaException invalid(String field) {
        return new SpartaException(ErrorCode.FIELD_INVALID, field);
    }
}
