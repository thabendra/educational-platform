package com.sparta.account.admin;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import com.sparta.account.user.UserStatus;

/**
 * The reads of the Customers and Vendors pages (ACC-13, FR-CM-01 to FR-CM-03, FR-VM-01, FR-VM-02, CR-25) and of the
 * action log (ACC-18, FR-CM-07, decision D70 a), in SQL (decision D30 a): optional filters, a count with the same
 * filter, and a vendor's latest invite.
 *
 * <ul>
 *   <li>Only profile and status columns are read: never a password hash, never anything of other services
 *       (NFR-PR-04).</li>
 *   <li>The search is {@code lower(column) LIKE lower(:pattern) ESCAPE '\'} (decision D31 a), the expression the
 *       trigram indexes of V4 are on. Customers match on their full name, username or email; vendors on vendor name
 *       or email.</li>
 *   <li>No status: every one but REMOVED. A status: only that one (REMOVED too: which statuses a list allows is the
 *       caller's rule).</li>
 *   <li>Newest first: created_at DESC, id DESC. A page past the last is empty, with the right total.</li>
 * </ul>
 * The count and the page are two statements: an account changing between them may make the page differ by one row
 * from the count (accepted in ACC-13).
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class AccountListQueries {

    /** A customer as the Super Admin sees them (FR-CM-01, FR-CM-03). */
    public record CustomerRow(UUID id, String firstName, String lastName, String username, String email,
            UserStatus status, Instant signedUpAt, Instant lastLoginAt, String suspensionReason, Instant suspendedAt) {

        @Override
        public String toString() {   // never the email or names (they are private to the admin's screen)
            return "CustomerRow[id=" + id + ", status=" + status + "]";
        }
    }

    /**
     * A vendor as the Super Admin sees them (FR-VM-02, CR-25).
     *
     * @param inviteStatus the latest invite link's SENT, USED or EXPIRED while the vendor is INVITED, else null
     */
    public record VendorRow(UUID id, String vendorName, String email, UserStatus status, Instant createdAt,
            String inviteStatus, String suspensionReason, Instant suspendedAt) {

        @Override
        public String toString() {
            return "VendorRow[id=" + id + ", status=" + status + ", inviteStatus=" + inviteStatus + "]";
        }
    }

    /** One page of a list and the number of rows of the whole list. */
    public record Page<T>(List<T> items, long totalItems) {
    }

    private static final String CUSTOMER_COLUMNS = "id, first_name, last_name, username, email, status, created_at, "
            + "last_login_at, suspension_reason, suspended_at";

    private static final String CUSTOMER_SEARCH = " AND (lower(first_name || ' ' || last_name) LIKE lower(:pattern) "
            + "ESCAPE '\\' OR lower(username) LIKE lower(:pattern) ESCAPE '\\' "
            + "OR lower(email) LIKE lower(:pattern) ESCAPE '\\')";

    private static final String VENDOR_SEARCH = " AND (lower(u.vendor_name) LIKE lower(:pattern) ESCAPE '\\' "
            + "OR lower(u.email) LIKE lower(:pattern) ESCAPE '\\')";

    /** The latest link of the vendor; its status shown only while INVITED, and a SENT one past its time as EXPIRED. */
    private static final String VENDOR_SELECT = "SELECT u.id, u.vendor_name, u.email, u.status, u.created_at, "
            + "u.suspension_reason, u.suspended_at, CASE WHEN u.status <> 'INVITED' THEN NULL "
            + "WHEN i.status = 'SENT' AND i.expires_at <= now() THEN 'EXPIRED' ELSE i.status END AS invite_status "
            + "FROM users u LEFT JOIN LATERAL (SELECT v.status, v.expires_at FROM vendor_invites v "
            + "WHERE v.user_id = u.id ORDER BY v.created_at DESC, v.id DESC LIMIT 1) i ON true";

    /**
     * The count and page statements of one list for each filter shape, built once from the fixed SQL above: the
     * search and the status only ever go in as parameters. Index: 2 when a status is given, + 1 when a search is.
     */
    private record Statements(String count, String page) {
    }

    private static final List<Statements> CUSTOMERS = statements("SELECT " + CUSTOMER_COLUMNS + " FROM users",
            "FROM users", " WHERE role = 'CUSTOMER'", "status", CUSTOMER_SEARCH, " ORDER BY created_at DESC, id DESC");

    private static final List<Statements> VENDORS = statements(VENDOR_SELECT, "FROM users u",
            " WHERE u.role = 'VENDOR'", "u.status", VENDOR_SEARCH, " ORDER BY u.created_at DESC, u.id DESC");

    private final NamedParameterJdbcTemplate sql;

    public AccountListQueries(NamedParameterJdbcTemplate sql) {
        this.sql = sql;
    }

    /**
     * A page of customers.
     *
     * @param search the cleaned search ({@link SearchText#clean}), or null for all
     * @param status the one status, or null for every one but REMOVED
     */
    public Page<CustomerRow> customers(String search, UserStatus status, int page, int pageSize) {
        MapSqlParameterSource args = filterArgs(search, status);
        Statements statements = CUSTOMERS.get(shape(search, status));
        long total = count(statements.count(), args);
        pageArgs(args, page, pageSize);
        List<CustomerRow> items = sql.query(statements.page(), args, AccountListQueries::customer);
        return new Page<>(items, total);
    }

    /** One customer, removed ones left out (FR-CM-03). */
    public Optional<CustomerRow> customer(UUID id) {
        return sql.query("SELECT " + CUSTOMER_COLUMNS + " FROM users WHERE id = :id AND role = 'CUSTOMER' "
                + "AND status <> 'REMOVED'", new MapSqlParameterSource("id", id), AccountListQueries::customer)
                .stream().findFirst();
    }

    /** One vendor as the Vendors page shows them, removed ones too (the reply of a suspend or reactivate, ACC-16). */
    public Optional<VendorRow> vendor(UUID id) {
        return sql.query(VENDOR_SELECT + " WHERE u.id = :id AND u.role = 'VENDOR'", new MapSqlParameterSource("id", id),
                AccountListQueries::vendor).stream().findFirst();
    }

    /**
     * A page of vendors.
     *
     * @param search the cleaned search, or null for all
     * @param status the one status (REMOVED shows the removed ones, CR-25), or null for every one but REMOVED
     */
    public Page<VendorRow> vendors(String search, UserStatus status, int page, int pageSize) {
        MapSqlParameterSource args = filterArgs(search, status);
        Statements statements = VENDORS.get(shape(search, status));
        long total = count(statements.count(), args);
        pageArgs(args, page, pageSize);
        List<VendorRow> items = sql.query(statements.page(), args, AccountListQueries::vendor);
        return new Page<>(items, total);
    }

    /**
     * An action_log row as the log shows it (ACC-18, CR-25).
     *
     * @param targetName the customer's username or the vendor's name as it is now (a removed vendor's reserved one)
     * @param oldName    the name before, for RENAME_VENDOR only; else null
     * @param reason     the Super Admin's reason, or null: private to the Super Admin, never logged
     */
    public record ActionLogRow(UUID id, String action, UUID targetId, String targetName, String oldName, String reason,
            Instant at) {

        @Override
        public String toString() {   // never the reason or the names
            return "ActionLogRow[id=" + id + ", action=" + action + ", targetId=" + targetId + "]";
        }
    }

    private static final String ACTION_LOG_FROM = " FROM action_log l JOIN users u ON u.id = l.target_id";
    private static final String ACTION_LOG_SELECT = "SELECT l.id, l.action, l.target_id, "
            + "coalesce(u.username, u.vendor_name, '') AS target_name, "
            + "CASE WHEN l.action = 'RENAME_VENDOR' THEN l.details ->> 'oldName' END AS old_name, "
            + "l.reason, l.created_at" + ACTION_LOG_FROM;
    private static final String ONE_TARGET = " WHERE l.target_id = :targetId";
    private static final String ACTION_LOG_ORDER = " ORDER BY l.created_at DESC, l.id DESC LIMIT :limit OFFSET :offset";

    /** The action log's statements, fixed text built once: for every account, and for one. */
    private static final Statements ACTION_LOG_ALL = new Statements("SELECT count(*)" + ACTION_LOG_FROM,
            ACTION_LOG_SELECT + ACTION_LOG_ORDER);
    private static final Statements ACTION_LOG_ONE = new Statements("SELECT count(*)" + ACTION_LOG_FROM + ONE_TARGET,
            ACTION_LOG_SELECT + ONE_TARGET + ACTION_LOG_ORDER);

    /**
     * A page of the action log, newest first (FR-CM-07). The join is on the account's id: every row's target is in
     * users, as the tombstones stay (CR-10).
     *
     * @param targetId one account's entries (its details page; the index (target_id, created_at)), or null for all
     */
    public Page<ActionLogRow> actionLog(UUID targetId, int page, int pageSize) {
        MapSqlParameterSource args = new MapSqlParameterSource();
        Statements statements = ACTION_LOG_ALL;
        if (targetId != null) {
            statements = ACTION_LOG_ONE;
            args.addValue("targetId", targetId);
        }
        long total = count(statements.count(), args);
        pageArgs(args, page, pageSize);
        List<ActionLogRow> items = sql.query(statements.page(), args,
                (row, n) -> new ActionLogRow(row.getObject("id", UUID.class), row.getString("action"),
                        row.getObject("target_id", UUID.class), row.getString("target_name"),
                        row.getString("old_name"), row.getString("reason"), instant(row, "created_at")));
        return new Page<>(items, total);
    }

    /** The admin home's numbers (ACC-20): customers and vendors but the removed ones, and NEW feedback items. */
    public record AdminCounts(long customers, long vendors, long newFeedback) {
    }

    /**
     * The admin home (ACC-20, FR-FB-05, NFR-PE-08): the three counts in one statement, with FILTER clauses. An
     * invited vendor counts (not REMOVED, as the Vendors page's default); the Super Admin is neither. The New count
     * reads the partial index feedback_new_idx.
     */
    public AdminCounts adminCounts() {
        return sql.queryForObject("SELECT "
                + "count(*) FILTER (WHERE role = 'CUSTOMER' AND status <> 'REMOVED') AS customers, "
                + "count(*) FILTER (WHERE role = 'VENDOR' AND status <> 'REMOVED') AS vendors, "
                + "(SELECT count(*) FROM feedback WHERE status = 'NEW') AS new_feedback FROM users",
                new MapSqlParameterSource(), (row, n) -> new AdminCounts(row.getLong("customers"),
                        row.getLong("vendors"), row.getLong("new_feedback")));
    }

    /** The four shapes of one list, in the order of {@link #shape}. */
    private static List<Statements> statements(String select, String from, String role, String statusColumn,
            String search, String order) {
        String allButRemoved = role + " AND " + statusColumn + " <> 'REMOVED'";
        String oneStatus = role + " AND " + statusColumn + " = :status";
        return List.of(allButRemoved, allButRemoved + search, oneStatus, oneStatus + search).stream()
                .map(where -> new Statements("SELECT count(*) " + from + where,
                        select + where + order + " LIMIT :limit OFFSET :offset"))
                .toList();
    }

    private static int shape(String search, UserStatus status) {
        return (status == null ? 0 : 2) + (search == null ? 0 : 1);
    }

    private static MapSqlParameterSource filterArgs(String search, UserStatus status) {
        MapSqlParameterSource args = new MapSqlParameterSource();
        if (status != null) {
            args.addValue("status", status.name());
        }
        if (search != null) {
            args.addValue("pattern", SearchText.contains(search));
        }
        return args;
    }

    private static void pageArgs(MapSqlParameterSource args, int page, int pageSize) {
        args.addValue("limit", pageSize);
        args.addValue("offset", (long) (page - 1) * pageSize);
    }

    private long count(String query, MapSqlParameterSource args) {
        Long total = sql.queryForObject(query, args, Long.class);
        return total == null ? 0 : total;
    }

    private static CustomerRow customer(ResultSet row, int n) throws SQLException {
        return new CustomerRow(row.getObject("id", UUID.class), row.getString("first_name"),
                row.getString("last_name"), row.getString("username"), row.getString("email"),
                UserStatus.valueOf(row.getString("status")), instant(row, "created_at"),
                instant(row, "last_login_at"), row.getString("suspension_reason"), instant(row, "suspended_at"));
    }

    private static VendorRow vendor(ResultSet row, int n) throws SQLException {
        return new VendorRow(row.getObject("id", UUID.class), row.getString("vendor_name"), row.getString("email"),
                UserStatus.valueOf(row.getString("status")), instant(row, "created_at"),
                row.getString("invite_status"), row.getString("suspension_reason"), instant(row, "suspended_at"));
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        Timestamp time = row.getTimestamp(column);
        return time == null ? null : time.toInstant();
    }
}
