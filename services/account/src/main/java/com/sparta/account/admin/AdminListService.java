package com.sparta.account.admin;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.google.protobuf.Timestamp;
import com.sparta.account.admin.AccountListQueries.ActionLogRow;
import com.sparta.account.admin.AccountListQueries.AdminCounts;
import com.sparta.account.admin.AccountListQueries.CustomerRow;
import com.sparta.account.admin.AccountListQueries.Page;
import com.sparta.account.admin.AccountListQueries.VendorRow;
import com.sparta.account.user.UserStatus;
import com.sparta.contracts.account.v1.AccountStatus;
import com.sparta.contracts.account.v1.ActionLogEntry;
import com.sparta.contracts.account.v1.AdminHome;
import com.sparta.contracts.account.v1.Customer;
import com.sparta.contracts.account.v1.InviteStatus;
import com.sparta.contracts.account.v1.ListAccountsRequest;
import com.sparta.contracts.account.v1.ListActionLogRequest;
import com.sparta.contracts.account.v1.ListActionLogResponse;
import com.sparta.contracts.account.v1.ListCustomersResponse;
import com.sparta.contracts.account.v1.ListVendorsResponse;
import com.sparta.contracts.account.v1.Vendor;
import com.sparta.contracts.common.v1.OffsetPageInfo;
import com.sparta.contracts.common.v1.OffsetPageRequest;
import com.sparta.platform.conventions.PageArgs;
import com.sparta.platform.conventions.PageArgs.OffsetPage;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.SpartaException;

/**
 * The Super Admin's Customers and Vendors pages (ACC-13, FR-CM-01 to FR-CM-03, FR-VM-01, FR-VM-02, CR-25), the
 * action log (ACC-18) and the admin home's counts (ACC-20): the arguments checked, the reads of
 * {@link AccountListQueries}, the replies of account.proto. The caller's role is
 * checked before (SUPER_ADMIN, by AccountGrpcService).
 *
 * <ul>
 *   <li>search: {@link SearchText}: CON-04's rules, at most 100 characters; empty is all.</li>
 *   <li>status: unset is every one but REMOVED. Customers: ACTIVE or SUSPENDED (customers are never INVITED, and
 *       can't be removed). Vendors: any, REMOVED shows the removed ones (CR-25). Else FIELD_INVALID on status.</li>
 *   <li>page and pageSize: {@link PageArgs#offset} (page from 1; a size above 100 is 100; below 1 is FIELD_INVALID).
 *       gRPC sends 0 when unset: page 1, and account.admin-list.page-size (decision D32 a).</li>
 *   <li>Errors name the GraphQL argument (search, status, page, pageSize, id).</li>
 * </ul>
 * Never logged: the search text and emails.
 */
@Service
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class AdminListService {

    /** The one Super Admin's name in the action log (ACC-18). */
    static final String ACTOR_NAME = "Super Admin";

    private static final Set<AccountStatus> CUSTOMER_STATUSES = Set.of(AccountStatus.ACTIVE, AccountStatus.SUSPENDED);

    private final AccountListQueries lists;
    private final int defaultPageSize;

    public AdminListService(AccountListQueries lists, AccountAdminProperties settings) {
        this.lists = lists;
        this.defaultPageSize = settings.adminList().pageSize();
    }

    /**
     * GetAdminHome (ACC-20, FR-FB-05): customers and vendors but the removed ones, and the NEW feedback items. A count
     * above what int32 holds is shown as the largest it holds.
     */
    public AdminHome home() {
        AdminCounts counts = lists.adminCounts();
        return AdminHome.newBuilder().setCustomerCount(int32(counts.customers()))
                .setVendorCount(int32(counts.vendors())).setNewFeedbackCount(int32(counts.newFeedback())).build();
    }

    /** ListCustomers: newest sign-ups first. */
    public ListCustomersResponse customers(ListAccountsRequest request) {
        String search = SearchText.clean(request.getSearch());
        AccountStatus status = request.getStatus();
        if (status != AccountStatus.ACCOUNT_STATUS_UNSPECIFIED && !CUSTOMER_STATUSES.contains(status)) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "status");
        }
        OffsetPage page = page(request.getPage());
        Page<CustomerRow> rows = lists.customers(search, status(status), page.page(), page.pageSize());
        ListCustomersResponse.Builder reply = ListCustomersResponse.newBuilder().setPageInfo(info(page, rows));
        rows.items().forEach(row -> reply.addItems(customer(row)));
        return reply.build();
    }

    /** GetCustomer: profile, status and dates only (FR-CM-03, NFR-PR-04); not a customer or removed is NOT_FOUND. */
    public Customer customer(String id) {
        UUID customerId;
        try {
            customerId = UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "id");
        }
        return customer(lists.customer(customerId).orElseThrow(() -> new SpartaException(ErrorCode.NOT_FOUND)));
    }

    /** One vendor's row (CR-25: the reason and the time while SUSPENDED); NOT_FOUND when there is no such vendor. */
    public Vendor vendor(UUID id) {
        return vendor(lists.vendor(id).orElseThrow(() -> new SpartaException(ErrorCode.NOT_FOUND)));
    }

    /** ListVendors: newest first; the counts are GraphQL's, from Video (BFF-05). */
    public ListVendorsResponse vendors(ListAccountsRequest request) {
        String search = SearchText.clean(request.getSearch());
        if (request.getStatus() == AccountStatus.UNRECOGNIZED) {
            throw new SpartaException(ErrorCode.FIELD_INVALID, "status");
        }
        OffsetPage page = page(request.getPage());
        Page<VendorRow> rows = lists.vendors(search, status(request.getStatus()), page.page(), page.pageSize());
        ListVendorsResponse.Builder reply = ListVendorsResponse.newBuilder().setPageInfo(info(page, rows));
        rows.items().forEach(row -> reply.addItems(vendor(row)));
        return reply.build();
    }

    /**
     * ListActionLog (ACC-18, FR-CM-07, FR-VM-10): newest first, every action, for all accounts or one (an empty
     * target_id is all; an id of no account, or one without actions, is an empty page, decision D72 a). The actor is
     * "Super Admin": there is one. Kept 1 year: the purge (ACC-23) reads account.retention.action-log-days, not this
     * read (decision D71 a).
     */
    public ListActionLogResponse actionLog(ListActionLogRequest request) {
        UUID targetId = null;
        if (!request.getTargetId().isEmpty()) {
            try {
                targetId = UUID.fromString(request.getTargetId());
            } catch (IllegalArgumentException e) {
                throw new SpartaException(ErrorCode.FIELD_INVALID, "targetId");
            }
        }
        OffsetPage page = page(request.getPage());
        Page<ActionLogRow> rows = lists.actionLog(targetId, page.page(), page.pageSize());
        ListActionLogResponse.Builder reply = ListActionLogResponse.newBuilder().setPageInfo(info(page, rows));
        rows.items().forEach(row -> reply.addItems(entry(row)));
        return reply.build();
    }

    private static ActionLogEntry entry(ActionLogRow row) {
        ActionLogEntry.Builder entry = ActionLogEntry.newBuilder().setId(row.id().toString()).setAction(row.action())
                .setActorName(ACTOR_NAME).setTargetId(row.targetId().toString()).setTargetName(row.targetName())
                .setAt(timestamp(row.at()));
        if (row.reason() != null) {
            entry.setReason(row.reason());
        }
        if (row.oldName() != null) {
            entry.setOldName(row.oldName());
        }
        return entry.build();
    }

    private OffsetPage page(OffsetPageRequest request) {
        return PageArgs.offset(request.getPage() == 0 ? null : request.getPage(),
                request.getPageSize() == 0 ? defaultPageSize : request.getPageSize());
    }

    private static UserStatus status(AccountStatus status) {
        return switch (status) {
            case ACCOUNT_STATUS_UNSPECIFIED -> null;
            case UNRECOGNIZED -> throw new SpartaException(ErrorCode.FIELD_INVALID, "status");
            default -> UserStatus.valueOf(status.name());
        };
    }

    private static OffsetPageInfo info(OffsetPage page, Page<?> rows) {
        return OffsetPageInfo.newBuilder().setPage(page.page()).setPageSize(page.pageSize())
                .setTotalItems(int32(rows.totalItems()))
                .setTotalPages(page.totalPages(rows.totalItems())).build();
    }

    private static int int32(long count) {
        return (int) Math.min(Integer.MAX_VALUE, count);
    }

    private static Customer customer(CustomerRow row) {
        Customer.Builder customer = Customer.newBuilder().setId(row.id().toString()).setFirstName(row.firstName())
                .setLastName(row.lastName()).setUsername(row.username()).setEmail(row.email())
                .setStatus(AccountStatus.valueOf(row.status().name())).setSignedUpAt(timestamp(row.signedUpAt()));
        if (row.lastLoginAt() != null) {
            customer.setLastLoginAt(timestamp(row.lastLoginAt()));
        }
        if (row.suspensionReason() != null) {
            customer.setSuspensionReason(row.suspensionReason());
        }
        if (row.suspendedAt() != null) {
            customer.setSuspendedAt(timestamp(row.suspendedAt()));
        }
        return customer.build();
    }

    private static Vendor vendor(VendorRow row) {
        Vendor.Builder vendor = Vendor.newBuilder().setId(row.id().toString()).setVendorName(row.vendorName())
                .setEmail(row.email()).setStatus(AccountStatus.valueOf(row.status().name()))
                .setCreatedAt(timestamp(row.createdAt()));
        if (row.inviteStatus() != null) {
            vendor.setInviteStatus(InviteStatus.valueOf(row.inviteStatus()));
        }
        if (row.suspensionReason() != null) {
            vendor.setSuspensionReason(row.suspensionReason());
        }
        if (row.suspendedAt() != null) {
            vendor.setSuspendedAt(timestamp(row.suspendedAt()));
        }
        return vendor.build();
    }

    private static Timestamp timestamp(Instant time) {
        return Timestamp.newBuilder().setSeconds(time.getEpochSecond()).setNanos(time.getNano()).build();
    }
}
