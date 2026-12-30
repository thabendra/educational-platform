package com.sparta.account.feedback;

import java.time.Instant;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.google.protobuf.ProtocolMessageEnum;
import com.google.protobuf.Timestamp;
import com.sparta.account.admin.AccountAdminProperties;
import com.sparta.account.feedback.FeedbackQueries.FeedbackRow;
import com.sparta.account.feedback.FeedbackQueries.Filter;
import com.sparta.account.feedback.FeedbackQueries.Page;
import com.sparta.account.grpc.Callers.Caller;
import com.sparta.contracts.account.v1.FeedbackCategory;
import com.sparta.contracts.account.v1.FeedbackItem;
import com.sparta.contracts.account.v1.FeedbackPriority;
import com.sparta.contracts.account.v1.FeedbackSeverity;
import com.sparta.contracts.account.v1.FeedbackStatus;
import com.sparta.contracts.account.v1.FeedbackType;
import com.sparta.contracts.account.v1.ListFeedbackRequest;
import com.sparta.contracts.account.v1.ListFeedbackResponse;
import com.sparta.contracts.common.v1.OffsetPageInfo;
import com.sparta.contracts.common.v1.OffsetPageRequest;
import com.sparta.platform.conventions.PageArgs;
import com.sparta.platform.conventions.PageArgs.OffsetPage;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

/**
 * The Super Admin's Feedback page (ACC-20, FR-FB-04, FR-FB-05): the list, one item, and Reviewed. The caller's role is
 * checked before (SUPER_ADMIN, by AccountGrpcService).
 *
 * <ul>
 *   <li>Filters: an UNSPECIFIED value is any. A value of no contract (UNRECOGNIZED) is FIELD_INVALID, naming the
 *       filter (type, category, severity, priority, status). Filters that can't match together, such as a severity
 *       with type IMPROVEMENT, are an empty page, not an error.</li>
 *   <li>page and pageSize: {@link PageArgs#offset}; unset (0) is page 1 and account.admin-list.page-size, as the
 *       Customers page (ACC-13).</li>
 *   <li>An id that is no UUID finds no item: NOT_FOUND, the only error of GetFeedback and MarkFeedbackReviewed.</li>
 *   <li>Reviewed: safe to repeat. Only the call that changes the item logs feedback.reviewed (decision D102 a), with
 *       the item's and the admin's id; the requestId comes from the log context.</li>
 * </ul>
 * Never logged: the title and the description.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class FeedbackAdminService {

    private static final Logger log = LoggerFactory.getLogger(FeedbackAdminService.class);

    private final FeedbackQueries queries;
    private final FeedbackStore store;
    private final int defaultPageSize;

    public FeedbackAdminService(FeedbackQueries queries, FeedbackStore store, AccountAdminProperties settings) {
        this.queries = queries;
        this.store = store;
        this.defaultPageSize = settings.adminList().pageSize();
    }

    /** ListFeedback: newest first, with the filters. */
    public ListFeedbackResponse list(ListFeedbackRequest request) {
        Filter filter = new Filter(filter(request.getType(), "", "type"),
                filter(request.getCategory(), AccountFeedbackProperties.CATEGORY, "category"),
                filter(request.getSeverity(), AccountFeedbackProperties.SEVERITY, "severity"),
                filter(request.getPriority(), AccountFeedbackProperties.PRIORITY, "priority"),
                filter(request.getStatus(), "", "status"));
        OffsetPage page = page(request.getPage());
        Page rows = queries.list(filter, page.page(), page.pageSize());
        ListFeedbackResponse.Builder reply = ListFeedbackResponse.newBuilder().setPageInfo(OffsetPageInfo.newBuilder()
                .setPage(page.page()).setPageSize(page.pageSize())
                .setTotalItems((int) Math.min(Integer.MAX_VALUE, rows.totalItems()))
                .setTotalPages(page.totalPages(rows.totalItems())));
        rows.items().forEach(row -> reply.addItems(item(row)));
        return reply.build();
    }

    /** GetFeedback: every field and the customer's username. */
    public FeedbackItem get(String id) {
        return item(queries.item(id(id)).orElseThrow(FeedbackAdminService::notFound));
    }

    /** MarkFeedbackReviewed: the item as it is afterwards, REVIEWED; already REVIEWED is returned unchanged. */
    public FeedbackItem markReviewed(Caller admin, String id) {
        UUID feedbackId = id(id);
        boolean changed = store.markReviewed(feedbackId);
        FeedbackItem item = item(queries.item(feedbackId).orElseThrow(FeedbackAdminService::notFound));
        if (changed) {
            log.atInfo().addKeyValue("event", "feedback.reviewed").addKeyValue("feedbackId", feedbackId)
                    .addKeyValue("actorId", admin.userId()).log("feedback.reviewed");
        }
        return item;
    }

    /** The table's value of a filter: null for UNSPECIFIED (any), the name without the proto's prefix otherwise. */
    private static <E extends Enum<E> & ProtocolMessageEnum> String filter(E value, String prefix, String field) {
        if ("UNRECOGNIZED".equals(value.name())) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, field);
        }
        if (value.getNumber() == 0) {
            return null;
        }
        return value.name().substring(prefix.length());
    }

    private OffsetPage page(OffsetPageRequest request) {
        return PageArgs.offset(request.getPage() == 0 ? null : request.getPage(),
                request.getPageSize() == 0 ? defaultPageSize : request.getPageSize());
    }

    private static UUID id(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw notFound();
        }
    }

    private static SpartaException notFound() {
        return new SpartaException(ErrorCode.NOT_FOUND);
    }

    private static FeedbackItem item(FeedbackRow row) {
        FeedbackItem.Builder item = FeedbackItem.newBuilder().setId(row.id().toString())
                .setType(FeedbackType.valueOf(row.type()))
                .setCategory(FeedbackCategory.valueOf(AccountFeedbackProperties.CATEGORY + row.category()))
                .setTitle(row.title()).setDescription(row.description())
                .setStatus(FeedbackStatus.valueOf(row.status())).setCreatedAt(timestamp(row.createdAt()));
        if (row.customerUsername() != null) {
            item.setCustomerUsername(row.customerUsername());
        }
        if (row.severity() != null) {
            item.setSeverity(FeedbackSeverity.valueOf(AccountFeedbackProperties.SEVERITY + row.severity()));
        }
        if (row.priority() != null) {
            item.setPriority(FeedbackPriority.valueOf(AccountFeedbackProperties.PRIORITY + row.priority()));
        }
        if (row.rating() != null) {
            item.setRating(row.rating());
        }
        return item.build();
    }

    private static Timestamp timestamp(Instant time) {
        return Timestamp.newBuilder().setSeconds(time.getEpochSecond()).setNanos(time.getNano()).build();
    }
}
