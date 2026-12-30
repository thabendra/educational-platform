package com.sparta.account.feedback;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The Super Admin's reads of the feedback table (ACC-20, FR-FB-04): the Feedback page and one item, each with the
 * customer's username.
 *
 * <ul>
 *   <li>One fixed statement for every filter shape (decision D101 a): a null filter is "any". No SQL is built from
 *       text. The table stays small (at most 5 a day per customer, kept 1 year), and the status filter can use the
 *       index (status, created_at).</li>
 *   <li>Newest first: created_at DESC, id DESC. A page past the last is empty, with the right total.</li>
 *   <li>The values are the table's: PROBLEM, UPLOAD, HIGH, NICE_TO_HAVE, NEW (no proto prefix).</li>
 * </ul>
 * The count and the page are two statements: an item sent between them may make the page differ by one row.
 */
@Repository
@ConditionalOnProperty(name = "sparta.migrate-only", havingValue = "false", matchIfMissing = true)
public class FeedbackQueries {

    /** The filters, each null for any. */
    public record Filter(String type, String category, String severity, String priority, String status) {
    }

    /** One feedback item as the Super Admin sees it. reviewedAt is stored, but neither contract shows it. */
    public record FeedbackRow(UUID id, String customerUsername, String type, String category, String severity,
            String priority, String title, String description, Integer rating, String status, Instant createdAt) {

        @Override
        public String toString() {   // never the title or the description: private, never logged
            return "FeedbackRow[id=" + id + ", type=" + type + ", category=" + category + ", status=" + status + "]";
        }
    }

    /** One page of the list and the number of items of the whole list. */
    public record Page(List<FeedbackRow> items, long totalItems) {
    }

    private static final String COLUMNS = "SELECT f.id, u.username, f.type, f.category, f.severity, f.priority, "
            + "f.title, f.description, f.rating, f.status, f.created_at FROM feedback f "
            + "JOIN users u ON u.id = f.customer_id ";

    private static final String WHERE = "WHERE (CAST(:type AS varchar) IS NULL OR f.type = :type) "
            + "AND (CAST(:category AS varchar) IS NULL OR f.category = :category) "
            + "AND (CAST(:severity AS varchar) IS NULL OR f.severity = :severity) "
            + "AND (CAST(:priority AS varchar) IS NULL OR f.priority = :priority) "
            + "AND (CAST(:status AS varchar) IS NULL OR f.status = :status) ";

    private static final String COUNT = "SELECT count(*) FROM feedback f " + WHERE;

    private static final String PAGE = COLUMNS + WHERE + "ORDER BY f.created_at DESC, f.id DESC "
            + "LIMIT :limit OFFSET :offset";

    private static final String ONE = COLUMNS + "WHERE f.id = :id";

    private final NamedParameterJdbcTemplate sql;

    public FeedbackQueries(NamedParameterJdbcTemplate sql) {
        this.sql = sql;
    }

    /**
     * A page of the Feedback page.
     *
     * @param page from 1
     */
    public Page list(Filter filter, int page, int pageSize) {
        MapSqlParameterSource args = new MapSqlParameterSource()
                .addValue("type", filter.type(), Types.VARCHAR)
                .addValue("category", filter.category(), Types.VARCHAR)
                .addValue("severity", filter.severity(), Types.VARCHAR)
                .addValue("priority", filter.priority(), Types.VARCHAR)
                .addValue("status", filter.status(), Types.VARCHAR);
        Long total = sql.queryForObject(COUNT, args, Long.class);
        args.addValue("limit", pageSize);
        args.addValue("offset", (long) (page - 1) * pageSize);
        return new Page(sql.query(PAGE, args, FeedbackQueries::row), total == null ? 0 : total);
    }

    /** One item, every field and the customer's username. */
    public Optional<FeedbackRow> item(UUID id) {
        return sql.query(ONE, new MapSqlParameterSource("id", id), FeedbackQueries::row).stream().findFirst();
    }

    private static FeedbackRow row(ResultSet row, int n) throws SQLException {
        Number rating = (Number) row.getObject("rating");
        return new FeedbackRow(row.getObject("id", UUID.class), row.getString("username"), row.getString("type"),
                row.getString("category"), row.getString("severity"), row.getString("priority"),
                row.getString("title"), row.getString("description"), rating == null ? null : rating.intValue(),
                row.getString("status"), row.getTimestamp("created_at").toInstant());
    }
}
